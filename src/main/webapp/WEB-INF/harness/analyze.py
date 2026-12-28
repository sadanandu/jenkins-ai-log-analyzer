"""Analyze the logs of one build with an AI model, in a process of its own.

The plugin sends the settings and secrets as one line of JSON on stdin and keeps stdin open. This process writes its run
log to stdout, one JSON record per line, and the finished report to the path it was given. It ends when stdin closes,
so it cannot outlive Jenkins.
"""

import json
import os
import shutil
import signal
import sys
import threading
import traceback
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path
from time import monotonic

if sys.version_info < (3, 10):
    sys.exit("AI Log Analyzer needs Python 3.10 or later, but python3 is " + sys.version.split()[0])

from file_sandbox import FileWorkerError, SRTWorker
from remote import MAX_REPLY_BYTES, MCP_PREFIX, McpClient, RemoteError, parse_object, post
from tool_dispatch import MAX_TOOL_CALLS, ToolTurn
from tool_registry import FILE_TOOLS, SEARCH_TOOL, ToolRegistry
from tools import MAX_REQUEST_BYTES, path_parts


MAX_MODEL_REQUESTS = MAX_TOOL_CALLS + 5
MAX_TOOL_CHARS = 300_000
MAX_LISTING_CHARS = 20_000
MODEL_TIMEOUT = 300.0
MIN_SECRET_CHARS = 16


class AnalysisError(Exception):
    """An expected failure, with a message for the user."""


def _now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


class Analysis:
    def __init__(self, settings: dict):
        self.settings = settings
        # Shorter keys are placeholders such as "ollama", which are also ordinary words in logs and reports.
        self.secrets = [key for key in (settings["apiKey"], settings["mcpToken"]) if len(key) >= MIN_SECRET_CHARS]
        self.options: dict = {"model": settings["model"]}
        self.tool_chars = 0
        self.mcp_calls = self.mcp_failures = 0
        self.searches = self.incomplete_searches = 0
        self.incomplete_reasons: set[str] = set()
        self.seen: set[str] = set()

    def redact(self, text: str) -> str:
        for secret in self.secrets:
            text = text.replace(secret, "[redacted]")
        return text

    def record(self, event: str, **fields) -> None:
        """Append to the run log. It names what was read, but does not repeat it."""
        print(self.redact(json.dumps({"time": _now(), "event": event, **fields})), flush=True)

    def run(self) -> None:
        root = Path(self.settings["logs"])
        self.files = {
            path.relative_to(root).as_posix(): path.stat().st_size for path in sorted(root.rglob("*")) if path.is_file()
        }
        if not sum(self.files.values()):
            raise AnalysisError("The console log is empty and no other log files were collected, so there is nothing to analyze.")

        with closing(SRTWorker(root)) as worker:
            try:  # Prove that the sandbox works before anything is sent anywhere.
                worker.read(next(iter(self.files)), 0)
            except FileWorkerError as error:
                raise AnalysisError(f"The sandbox for the log tools could not start, so nothing was sent. {str(error)[:1000]}") from None
            self.turn = ToolTurn(ToolRegistry({"read": worker.read, "search_logs": worker.search_logs}))
            mcp_tools, mcp_status = self.connect_mcp()
            answer = self.converse(mcp_tools)

        if self.mcp_failures:  # A server can list its tools without checking the token.
            mcp_status += f" {self.mcp_failures} of {self.mcp_calls} MCP calls failed; the run log has the reasons."
        header = f"Written {_now()} by {self.settings['model']} after {self.turn.calls} tool calls. {mcp_status}\n{self.coverage()}"
        text = self.redact(f"{header}\n\n{answer}\n")
        Path(self.settings["report"]).write_text(text, encoding="utf-8", errors="replace")

    def connect_mcp(self) -> tuple[list[dict], str]:
        """Check for the optional MCP server. Without it the log alone is analyzed, and the report says so."""
        self.mcp = None
        if not self.settings["mcpUrl"]:
            self.record("mcp", status="not configured")
            return [], "No MCP server is configured, so only the build's logs were used."
        try:
            client = McpClient(self.settings["mcpUrl"], self.settings["mcpToken"], self.settings["mcpProxy"])
            tools = json.loads(self.redact(json.dumps(client.connect())))
            if not tools:
                raise RemoteError("it offers no tools marked read-only")
        except Exception as error:  # The server is optional, and its replies can have any shape.
            reason = str(error) if isinstance(error, RemoteError) else "its reply is not valid"
            self.record("mcp", status="not available", reason=reason)
            return [], f"The MCP server was not available ({reason}), so only the build's logs were used."
        self.mcp = client
        self.record("mcp", status="available", tools=[tool["function"]["name"] for tool in tools])
        return tools, f"The MCP server was available with {len(tools)} read-only tools."

    def coverage(self) -> str:
        """Say what the report rests on, as counted here and not by the model."""
        collection = self.settings["collection"]
        workspace = {path for path in self.files if path.startswith("workspace/")}
        lines = [f"Workspace files: {len(workspace)} collected, {sum(collection['skipped'].values())} skipped, "
                 f"{len(workspace & self.seen)} searched or read.", *collection["problems"]]
        if self.incomplete_searches:
            lines.append(f"{self.incomplete_searches} of {self.searches} searches were incomplete "
                         f"({', '.join(sorted(self.incomplete_reasons))}), so something can be missing below. Check any "
                         "statement that something is absent, is the only one, or occurs a number of times.")
        return "\n".join(lines)

    def listing(self) -> str:
        """Name the files that the model can read, and count the ones that it cannot."""
        collection = self.settings["collection"]
        shortened = {item["path"]: item["size"] for item in collection["collected"] if item["size"] != item["kept"]}
        lines, chars = [], 0
        for path, size in self.files.items():
            cut = f", only the start and end of {shortened[path]} bytes" if path in shortened else ""
            lines.append(f"- {path} ({size} bytes{cut})")
            chars += len(lines[-1])
            if chars > MAX_LISTING_CHARS:
                lines[-1] = f"{len(self.files) - len(lines) + 1} more files are not listed. search_logs covers them too."
                break
        lines += [f"Not collected: {count} x {reason}" for reason, count in collection["skipped"].items()]
        return "\n".join(lines + collection["problems"])

    def converse(self, mcp_tools: list[dict]) -> str:
        """Let the model call tools until it writes the report."""
        messages = [
            {"role": "system", "content": Path(__file__).with_name("SYSTEM_PROMPT").read_text(encoding="utf-8")},
            {"role": "user", "content": f"Build result: {self.settings['result']}\n\nLog files:\n{self.listing()}"},
        ]
        self.options["tools"] = [
            {"type": "function", "function": {**tool, "parameters": schema}} for tool, schema in FILE_TOOLS
        ] + mcp_tools
        for _ in range(MAX_MODEL_REQUESTS):
            if self.turn.exhausted or self.tool_chars > MAX_TOOL_CHARS:
                self.options["tool_choice"] = "none"
            message, calls, finish_reason = self.ask_model(messages)
            messages.append(message)
            for call_id, name, arguments in calls:
                messages.append({"role": "tool", "tool_call_id": call_id, "content": self.call_tool(name, arguments)})
            if not calls:
                content = message.get("content")
                if not isinstance(content, str) or not content.strip():
                    raise AnalysisError("The model returned neither a report nor a tool call.")
                cut = "\n\n[The model reached its output limit, so this report is incomplete.]"
                return content.strip() + (cut if finish_reason == "length" else "")
        raise AnalysisError(f"The model did not finish its report within {MAX_MODEL_REQUESTS} requests.")

    def ask_model(self, messages: list[dict]) -> tuple[dict, list[tuple[str, str, str]], object]:
        started = monotonic()
        try:
            with post(self.settings["url"], {**self.options, "messages": messages}, headers={},
                      secret=self.settings["apiKey"], proxy=self.settings["proxy"], timeout=MODEL_TIMEOUT) as response:
                reply = parse_object(response.read(MAX_REPLY_BYTES + 1))
            choice = reply["choices"][0]
            message = choice["message"]
            calls = [
                (call["id"], str(call["function"]["name"]), str(call["function"]["arguments"] or "{}"))
                for call in message.get("tool_calls") or []
            ]
        except RemoteError as error:
            # Newer OpenAI models take function tools on this API only with reasoning turned off, and say so.
            if error.status == 400 and "reasoning_effort" in error.body and "reasoning_effort" not in self.options:
                self.options["reasoning_effort"] = "none"
                return self.ask_model(messages)
            self.record("model", error=str(error), reply="" if error.status in (401, 403) else self.redact(error.body)[:1000])
            raise AnalysisError(f"The model server could not be used ({error}). The run log may have details.") from None
        except (KeyError, IndexError, TypeError, AttributeError):
            raise AnalysisError("The model server's reply is not a valid Chat Completions response.") from None
        self.record("model", seconds=round(monotonic() - started, 1), usage=reply.get("usage"))
        return message, calls, choice.get("finish_reason")

    def call_tool(self, name: str, arguments: str) -> str:
        """Run one tool call. Every failure goes back to the model as text."""
        coverage = {}
        if self.turn.exhausted or self.tool_chars > MAX_TOOL_CHARS:
            output, failed = "The limit for tool calls is reached. Write the report from what you have.", True
        elif name.startswith(MCP_PREFIX) and self.mcp:
            self.turn.calls += 1
            self.mcp_calls += 1
            try:
                if len(arguments) > MAX_REQUEST_BYTES:
                    raise RemoteError("The arguments are too long.")
                try:
                    parsed = parse_object(arguments.encode())
                except (RemoteError, UnicodeError):
                    raise RemoteError("Invalid JSON arguments.") from None
                output, failed = self.mcp.call(name, parsed)
            except Exception as error:  # As in connect_mcp.
                output, failed = f"Error: {error if isinstance(error, RemoteError) else 'invalid reply'}", True
            self.mcp_failures += failed
        else:
            output, failed = self.turn.run(name, arguments)
            if not failed:
                coverage = self.note_coverage(name, json.loads(arguments)["path"], json.loads(output))
        output = self.redact(output)
        self.tool_chars += len(output)
        self.record("tool", name=name[:100], arguments=arguments[:2000], failed=failed, chars=len(output), **coverage,
                    **({"error": output[:300]} if failed else {}))
        return output

    def note_coverage(self, name: str, path: str, result: dict) -> dict:
        """Remember which files a log tool covered, and return what the run log should say about it."""
        path = "/".join(path_parts(path, allow_directory=True))
        if name != SEARCH_TOOL["name"]:
            self.seen.add(path)
            return {"complete": result["next_offset"] is None}
        self.searches += 1
        reasons = result["incomplete_reasons"]
        self.incomplete_searches += bool(reasons)
        self.incomplete_reasons.update(reasons)
        # Without its whole text, only the files with matches are known to have been searched.
        whole = not set(reasons) - {"matches", "response_bytes"}
        self.seen.update(
            file for file in self.files if whole and (not path or file == path or file.startswith(path + "/"))
        )
        self.seen.update(result["matches_per_file"])
        return {"complete": not reasons, "reasons": reasons, "matches": result["total_matches"],
                "shown": len(result["matches"])}


def _end_with_jenkins() -> None:
    os.read(0, 1)  # Returns when Jenkins closes the pipe or is gone.
    os.kill(os.getpid(), signal.SIGTERM)


def main() -> None:
    # SystemExit unwinds through the sandbox's cleanup, which a plain SIGTERM would skip.
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    analysis = Analysis(json.loads(sys.stdin.buffer.readline()))
    threading.Thread(target=_end_with_jenkins, daemon=True).start()
    try:
        analysis.run()
        analysis.record("end", status="completed")
    except AnalysisError as error:
        analysis.record("end", status="failed", message=str(error))
    except Exception:
        print(analysis.redact(traceback.format_exc()), file=sys.stderr)
        analysis.record("end", status="failed", message="An unexpected error stopped the analysis. The Jenkins system log has details.")
    finally:
        shutil.rmtree(analysis.settings["logs"], ignore_errors=True)  # Jenkins may not be there to do it.


if __name__ == "__main__":
    main()
