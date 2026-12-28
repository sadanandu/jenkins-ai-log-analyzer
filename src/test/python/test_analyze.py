"""Run the agent loop and the MCP client against scripted HTTP servers on localhost."""

import json
import sys
import threading
import unittest
from contextlib import redirect_stdout
from http.server import BaseHTTPRequestHandler, HTTPServer
from io import StringIO
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main/webapp/WEB-INF/harness"))

import analyze  # noqa: E402
from file_sandbox import FileWorkerError  # noqa: E402
from remote import McpClient, RemoteError  # noqa: E402
from tool_dispatch import MAX_TOOL_CALLS, ToolTurn  # noqa: E402
from tool_registry import ToolRegistry  # noqa: E402

KEY, TOKEN = "model-key-123456", "mcp-token-123456"
FOUND = {"note": "", "matches": [], "total_matches": 0, "files_with_matches": 0, "matches_per_file": {},
         "complete": True, "skipped": {}, "incomplete_reasons": []}
NO_FILES = {"collected": [], "skipped": {}, "problems": []}
PAGE = {"header": "h", "text": f"ERROR: boom {TOKEN}", "footer": "f", "next_offset": None}


def say(content, **choice):
    return {"choices": [{"message": {"role": "assistant", "content": content}, **choice}], "usage": {"total_tokens": 5}}


def call(*calls):
    return {"choices": [{"message": {"role": "assistant", "content": None, "tool_calls": [
        {"id": f"c{i}", "type": "function", "function": {"name": name, "arguments": arguments}}
        for i, (name, arguments) in enumerate(calls)
    ]}}]}


class Server:
    """Answer each POST with handler(path, headers, body), which returns (status, headers, bytes)."""

    def __init__(self, test, handler):
        self.requests = []
        server = self

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                server.requests.append((dict(self.headers), body))
                status, headers, data = handler(body, self.headers)
                self.send_response(status)
                for name, value in {"Content-Length": len(data), **headers}.items():
                    self.send_header(name, str(value))
                self.end_headers()
                self.wfile.write(data)

            do_GET = do_POST

            def log_message(self, *_):
                pass

        self.http = HTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=self.http.serve_forever, args=(0.01,), daemon=True).start()
        test.addCleanup(self.http.server_close)
        test.addCleanup(self.http.shutdown)
        self.url = f"http://127.0.0.1:{self.http.server_port}/"


def mcp_server(test, *, sse=False, tools=None, results=None):
    tools = tools or [
        {"name": "get_file", "description": "Read", "inputSchema": {"type": "object"}, "annotations": {"readOnlyHint": True}},
        {"name": "delete_file", "inputSchema": {"type": "object"}, "annotations": {"readOnlyHint": False}},
        {"name": "unmarked", "inputSchema": {"type": "object"}},
        {"name": "read", "inputSchema": {"type": "object"}, "annotations": {"readOnlyHint": True}},
    ]

    def handler(body, headers):
        if headers.get("Authorization") != f"Bearer {TOKEN}":
            return 401, {}, b"no"
        if "id" not in body:
            return 202, {}, b""
        method, extra = body["method"], {}
        if method == "initialize":
            result, extra = {"protocolVersion": "2025-06-18"}, {"Mcp-Session-Id": "s1"}
        elif headers.get("Mcp-Session-Id") != "s1" or headers.get("MCP-Protocol-Version") != "2025-06-18":
            return 400, {}, b""
        elif method == "tools/list":  # Two pages.
            start = int(body["params"].get("cursor", 0))
            result = {"tools": tools[start:start + 2]}
            if start + 2 < len(tools):
                result["nextCursor"] = str(start + 2)
        else:
            result = (results or {}).get(body["params"]["name"], {"content": [
                {"type": "text", "text": "source"}, {"type": "resource", "resource": {"text": f"code {TOKEN}"}},
                {"type": "image", "data": "x"},
            ]})
        reply = json.dumps({"jsonrpc": "2.0", "id": body["id"], "result": result}).encode()
        if sse:
            note = b'event: message\ndata: {"jsonrpc":"2.0","method":"notifications/progress"}\n\n'
            return 200, {"Content-Type": "text/event-stream", **extra}, b": hi\n" + note + b"data: " + reply + b"\n\n"
        return 200, {"Content-Type": "application/json", **extra}, reply

    return Server(test, handler)


class AnalyzeTests(unittest.TestCase):
    def analyze(self, replies, *, log="log", worker=None, mcp_url="", result="FAILURE", files=None, collection=NO_FILES):
        """Run one analysis and return its report, run log records, and the model's requests."""
        replies = iter(replies)

        def model(body, headers):
            reply = next(replies)
            return reply if isinstance(reply, tuple) else (200, {}, json.dumps(reply).encode())

        server = Server(self, model)
        self.worker = worker or Mock(**{"read.return_value": PAGE, "search_logs.return_value": FOUND})
        with TemporaryDirectory() as directory:
            logs, report = Path(directory, "logs"), Path(directory, "report.txt")
            for path, text in {"console/console-001.log": log, **(files or {})}.items():
                (logs / path).parent.mkdir(parents=True, exist_ok=True)
                (logs / path).write_text(text)
            settings = {"logs": str(logs), "collection": collection, "report": str(report), "result": result, "url": server.url, "model": "m",
                        "apiKey": KEY, "proxy": "", "mcpUrl": mcp_url, "mcpToken": TOKEN, "mcpProxy": ""}
            output = StringIO()
            with patch.object(analyze, "SRTWorker", return_value=self.worker), redirect_stdout(output):
                try:
                    analyze.Analysis(settings).run()
                    error = None
                except analyze.AnalysisError as failure:
                    error = str(failure)
            text = report.read_text() if report.exists() else None
        self.assertNotIn(KEY, output.getvalue() + str(text) + str(error))
        self.assertNotIn(TOKEN, output.getvalue() + str(text) + str(error))
        return text, error, [json.loads(line) for line in output.getvalue().splitlines()], server.requests

    def test_model_reads_the_log_through_tools_and_the_report_is_saved(self):
        text, error, records, requests = self.analyze([
            call(("search_logs", '{"query":"ERROR","path":"."}'), ("read", '{"path":"console/console-001.log","offset":3}')),
            say(f"1. Root cause: boom {TOKEN}"),
        ])
        self.assertIsNone(error)
        self.assertIn("No MCP server is configured, so only the build's logs were used.", text)
        self.assertIn("1. Root cause: boom [redacted]", text)
        self.worker.search_logs.assert_called_once_with("ERROR", ".", False)
        self.worker.read.assert_called_with("console/console-001.log", 3)
        self.assertEqual([record["event"] for record in records], ["mcp", "model", "tool", "tool", "model"])
        headers, first = requests[0]
        self.assertEqual(headers["Authorization"], f"Bearer {KEY}")
        self.assertEqual([tool["function"]["name"] for tool in first["tools"]], ["read", "search_logs"])
        self.assertIn("FAILURE", first["messages"][1]["content"])
        self.assertNotIn("boom", json.dumps(first))
        roles = [(message["role"], message.get("tool_call_id")) for message in requests[1][1]["messages"]]
        self.assertEqual(roles[2:], [("assistant", None), ("tool", "c0"), ("tool", "c1")])
        self.assertNotIn(TOKEN, json.dumps(requests[1][1]))

    def test_placeholder_keys_are_not_redacted(self):
        settings = {"model": "m", "apiKey": "ollama", "mcpToken": "x" * analyze.MIN_SECRET_CHARS}
        self.assertEqual(analyze.Analysis(settings).redact("ollama " + "x" * 16), "ollama [redacted]")

    def test_nothing_is_sent_if_the_sandbox_cannot_start_or_the_log_is_empty(self):
        broken = Mock(**{"read.side_effect": FileWorkerError("Install SRT")})
        text, error, _, requests = self.analyze([], worker=broken)
        self.assertRegex(error, "sandbox .* could not start.*Install SRT")
        self.assertEqual((text, requests), (None, []))
        self.assertIn("empty", self.analyze([], log="")[1])

    def test_workspace_files_are_listed_and_their_coverage_is_reported(self):
        files = {"workspace/a/one.log": "1", "workspace/a/two.log": "22", "workspace/b.txt": "333"}
        collection = {
            "collected": [{"path": "workspace/a/one.log", "size": 1, "kept": 1},
                          {"path": "workspace/b.txt", "size": 9000, "kept": 3}],
            "skipped": {"binary": 2, "symbolic link": 1}, "problems": ["No files were collected from x."],
        }
        capped = {**FOUND, "complete": False, "incomplete_reasons": ["matches"], "total_matches": 70}
        partly = {**FOUND, "complete": False, "incomplete_reasons": ["deadline"], "total_matches": 1,
                  "matches_per_file": {"workspace/a/two.log": 1}}
        worker = Mock(**{"read.return_value": PAGE, "search_logs.side_effect": [capped, partly, FOUND]})
        text, error, records, requests = self.analyze([
            call(("search_logs", '{"query":"x","path":"./workspace//a/","newest_first":true}')), say("done"),
        ], worker=worker, files=files, collection=collection)
        self.assertIsNone(error)
        listing = requests[0][1]["messages"][1]["content"]
        for line in ("- console/console-001.log (3 bytes)", "- workspace/a/one.log (1 bytes)",
                     "- workspace/b.txt (3 bytes, only the start and end of 9000 bytes)", "Not collected: 2 x binary",
                     "No files were collected from x."):
            self.assertIn(line + "\n", listing + "\n")
        self.assertIn("Workspace files: 3 collected, 3 skipped, 2 searched or read.\nNo files were collected from x.\n"
                      "1 of 1 searches were incomplete (matches), so something can be missing", text)
        record = [record for record in records if record["event"] == "tool"][0]
        self.assertEqual([record[key] for key in ("complete", "reasons", "matches", "shown")], [False, ["matches"], 70, 0])

        text = self.analyze([
            call(("search_logs", '{"query":"x","path":"."}'), ("read", '{"path":"workspace/b.txt"}')), say("done"),
        ], worker=worker, files=files)[0]
        self.assertIn("2 searched or read", text)
        self.assertIn("incomplete (deadline)", text)
        text = self.analyze([call(("search_logs", '{"query":"x","path":"."}')), say("done")], worker=worker, files=files)[0]
        self.assertIn("3 searched or read", text)
        self.assertNotIn("incomplete", text)

    def test_long_list_of_files_is_cut_with_a_count(self):
        files = {f"workspace/{i:03}-{'x' * 200}.log": "1" for i in range(150)}
        _, error, _, requests = self.analyze([say("done")], files=files)
        self.assertIsNone(error)
        lines = requests[0][1]["messages"][1]["content"].splitlines()
        named = sum(line.startswith("- ") for line in lines)
        self.assertLess(named, 100)
        self.assertEqual(lines[-1], f"{151 - named} more files are not listed. search_logs covers them too.")

    def test_tool_errors_go_back_to_the_model(self):
        bad = [("read", '{"path":"../../etc/passwd"}'), ("read", '{"path":"/etc/passwd"}'), ("shell", "{}"),
               ("mcp_get_file", "{}"), ("read", "not json")]
        text, error, records, requests = self.analyze([call(*bad), say("done")])
        self.assertIsNone(error)
        self.assertEqual([r["failed"] for r in records if r["event"] == "tool"], [True] * len(bad))
        self.assertEqual(self.worker.read.call_count, 1)  # Only the check that the sandbox works.

    def test_call_budget_turns_tools_off(self):
        search = call(("search_logs", '{"query":"x","path":"."}'))
        text, error, _, requests = self.analyze([search] * (MAX_TOOL_CALLS + 1) + [say("done")])
        self.assertIsNone(error)
        self.assertEqual(self.worker.search_logs.call_count, MAX_TOOL_CALLS)
        self.assertNotIn("tool_choice", requests[MAX_TOOL_CALLS - 1][1])
        self.assertEqual(requests[-1][1]["tool_choice"], "none")
        self.assertIn("did not finish", self.analyze([search] * 100)[1])

    def test_model_failures_are_explained(self):
        cases = [
            ((401, {}, f"bad {KEY} LEAK".encode()), "HTTP 401"), ((500, {}, b"x"), "HTTP 500"),
            ((302, {"Location": "http://127.0.0.1:1/"}, b""), "HTTP 302"), ((200, {}, b"<html>"), "not valid"),
            ({}, "not a valid Chat"), ({"choices": [1]}, "not a valid Chat"), (say(None), "neither a report"),
            (call(("read", "{}"))["choices"][0], "not a valid Chat"),
            ({"choices": [{"message": {"tool_calls": [{"id": 1}]}}]}, "not a valid Chat"),
        ]
        for reply, expected in cases:
            with self.subTest(reply=reply):
                text, error, records, _ = self.analyze([reply])
                self.assertIn(expected, error)
                self.assertNotIn("LEAK", json.dumps(records))
        self.assertNotIn(KEY[:-1], json.dumps(self.analyze([(500, {}, b"x" * (1001 - len(KEY)) + KEY.encode())])[2]))
        self.assertIn("incomplete", self.analyze([say("part \ud800", finish_reason="length")])[0])

    def test_reasoning_is_turned_off_only_if_the_server_asks(self):
        refusal = (400, {}, b"Function tools with reasoning_effort are not supported. Set reasoning_effort to 'none'.")
        text, error, _, requests = self.analyze([refusal, say("done")])
        self.assertIsNone(error)
        self.assertEqual([body.get("reasoning_effort") for _, body in requests], [None, "none"])
        self.assertIn("HTTP 400", self.analyze([refusal, refusal])[1])

    def test_mcp_tools_are_offered_read_only_and_never_replace_log_tools(self):
        for sse in (False, True):
            with self.subTest(sse=sse):
                server = mcp_server(self, sse=sse)
                text, error, records, requests = self.analyze([
                    call(("mcp_get_file", '{"path":"a"}'), ("mcp_delete_file", "{}"), ("mcp_unmarked", "{}"),
                         ("mcp_get_file", "{not json"), ("mcp_get_file", "[]")), say("done"),
                ], mcp_url=server.url)
                self.assertIsNone(error)
                self.assertIn("available with 2 read-only tools. 4 of 5 MCP calls failed", text)
                names = [tool["function"]["name"] for tool in requests[0][1]["tools"]]
                self.assertEqual(names, ["read", "search_logs", "mcp_get_file", "mcp_read"])
                called = [body["params"]["name"] for _, body in server.requests if body["method"] == "tools/call"]
                self.assertEqual(called, ["get_file"])
                self.assertEqual([message["content"] for message in requests[1][1]["messages"][3:]],
                                 ["source\ncode [redacted]\n[image content omitted]"] + ["Error: Unknown tool."] * 2
                                 + ["Error: Invalid JSON arguments."] * 2)

    def test_unavailable_mcp_server_leaves_the_log_analysis_working(self):
        def fixed(*reply):
            return Server(self, lambda *_: reply).url

        writes_only = mcp_server(self, tools=[{"name": "w", "inputSchema": {}, "annotations": {"readOnlyHint": False}}])
        cases = [("http://127.0.0.1:1/", "no connection"), ("file:///etc/passwd", "http://"), (fixed(401, {}, b""), "HTTP 401"),
                 (fixed(307, {"Location": "http://127.0.0.1:1/"}, b""), "HTTP 307"), (fixed(200, {}, b"[]"), "not valid"),
                 (fixed(200, {"Content-Type": "text/event-stream"}, b"data: {}\n\n"), "ended its reply"),
                 (writes_only.url, "no tools marked read-only"),
                 (mcp_server(self, tools=[7, 8]).url, "reply is not valid")]
        for url, reason in cases:
            with self.subTest(url=url):
                text, error, records, requests = self.analyze([say("done")], mcp_url=url)
                self.assertIsNone(error)
                self.assertRegex(text, f"MCP server was not available .*{reason}.* only the build's logs were used")
                self.assertEqual(len(requests[0][1]["tools"]), 2)

    def test_mcp_results_are_bounded_and_errors_are_marked(self):
        server = mcp_server(self, results={
            "get_file": {"content": [{"type": "text", "text": "x" * 120_000}]},
            "read": {"content": [{"type": "text", "text": "denied"}], "isError": True},
        })
        client = McpClient(server.url, TOKEN, "")
        client.connect()
        text, failed = client.call("mcp_get_file", {})
        self.assertRegex(text, r"x\n\[20000 more characters omitted\]$")
        self.assertFalse(failed)
        self.assertEqual(client.call("mcp_read", {}), ("denied", True))
        with self.assertRaises(RemoteError):
            client.call("delete_file", {})


class ToolTurnTests(unittest.TestCase):
    """Kept from the harness's tests, which ran these through its provider clients."""

    def test_failed_worker_does_not_fall_back_to_host_read(self):
        host_file = Path(__file__).name
        worker = Mock(side_effect=FileWorkerError("The SRT worker timed out."))
        output, is_error = ToolTurn(ToolRegistry({"read": worker})).run("read", {"path": host_file})
        self.assertTrue(is_error)
        self.assertEqual(json.loads(output), {"error": "The SRT worker timed out."})
        worker.assert_called_once_with(host_file, 0)

    def test_invalid_paths_do_not_reach_the_worker(self):
        worker = Mock()
        for path in ("/other/run.log", "../run.log", "jobs/../run.log", "test\0.log"):
            with self.subTest(path=path):
                self.assertTrue(ToolTurn(ToolRegistry({"read": worker})).run("read", {"path": path})[1])
        worker.assert_not_called()

    def test_search_validation_precedes_the_worker_and_enforces_exact_argument_shape(self):
        worker = Mock()
        turn = ToolTurn(ToolRegistry({"search_logs": worker}))
        for arguments in (
            {"path": "."}, {"query": "hit"}, {"query": "hit", "path": ".", "offset": 0},
            {"query": 3, "path": "."}, {"query": "hit", "path": 3},
            {"query": "hit", "path": "logs/../run"}, {"query": "hit", "path": "/outside"},
            {"query": "[", "path": "."}, {"query": "hit", "path": ".", "newest_first": 1}, '{"query":"hit","path":".","path":"run"}',
        ):
            with self.subTest(arguments=arguments):
                output, failed = turn.run("search_logs", arguments)
                self.assertTrue(failed)
                self.assertIn("error", json.loads(output))
        worker.assert_not_called()


if __name__ == "__main__":
    unittest.main()
