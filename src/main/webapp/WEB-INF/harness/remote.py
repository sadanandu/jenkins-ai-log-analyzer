"""Send JSON to the model and MCP servers, using only the standard library."""

import json
from contextlib import contextmanager
from http.client import HTTPException
from time import monotonic
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


MAX_REPLY_BYTES = 8 * 1024 * 1024
MCP_VERSION = "2025-11-25"
MCP_TIMEOUT = 30.0
MCP_MAX_PAGES = 20
MCP_MAX_TOOLS = 40
MCP_MAX_RESULT_CHARS = 100_000
MCP_PREFIX = "mcp_"


class RemoteError(Exception):
    """A failed exchange. The message never holds the request, so it is safe to show."""

    def __init__(self, message: str, *, status: int = 0, body: str = ""):
        super().__init__(message)
        self.status = status
        self.body = body


class _NoRedirect(HTTPRedirectHandler):
    """A redirect would send the Authorization header on to another address."""

    def redirect_request(self, *args):
        return None


@contextmanager
def post(url: str, body: dict, *, headers: dict, secret: str, proxy: str, timeout: float):
    """Yield the response to a JSON POST."""
    if urlsplit(url).scheme not in ("http", "https"):
        raise RemoteError("the URL must start with http:// or https://")
    headers = {"Content-Type": "application/json", **headers}
    if secret:
        headers["Authorization"] = f"Bearer {secret}"
    opener = build_opener(_NoRedirect, ProxyHandler({"http": proxy, "https": proxy} if proxy else {}))
    try:
        with opener.open(Request(url, json.dumps(body).encode(), headers), timeout=timeout) as response:
            yield response
    except HTTPError as error:
        with error:
            raise RemoteError(f"HTTP {error.code}", status=error.code,
                              body=error.read(10_000).decode("utf-8", "replace")) from None
    except OSError as error:
        raise RemoteError(f"no connection: {getattr(error, 'reason', None) or error or 'timed out'}") from None
    except HTTPException:
        raise RemoteError("the connection broke or the URL is not valid") from None
    except ValueError:  # Not repeated: the message can contain the Authorization header.
        raise RemoteError("the URL or the key is not valid") from None


def parse_object(data: bytes) -> dict:
    try:
        value = json.loads(data)
    except (ValueError, RecursionError):
        value = None
    if not isinstance(value, dict) or len(data) > MAX_REPLY_BYTES:
        raise RemoteError("the reply is not valid")
    return value


class McpClient:
    """Offer the read-only tools of one MCP server over Streamable HTTP, protocol version 2025-11-25."""

    def __init__(self, url: str, token: str, proxy: str):
        self._send = {"url": url, "secret": token, "proxy": proxy, "timeout": MCP_TIMEOUT}
        self._headers = {"Accept": "application/json, text/event-stream"}
        self._id = 0
        self._names: dict[str, str] = {}

    def connect(self) -> list[dict]:
        """Start a session and return the tools as Chat Completions definitions."""
        started = self._request("initialize", {
            "protocolVersion": MCP_VERSION, "capabilities": {},
            "clientInfo": {"name": "jenkins-ai-log-analyzer", "version": "1"},
        })
        self._headers["MCP-Protocol-Version"] = str(started.get("protocolVersion"))
        self._post({"method": "notifications/initialized"})

        definitions, cursor = [], None
        for _ in range(MCP_MAX_PAGES):
            page = self._request("tools/list", {"cursor": cursor} if cursor else {})
            for tool in page.get("tools") or []:
                name = MCP_PREFIX + tool["name"]
                valid = len(name) <= 64 and name.replace("-", "_").isidentifier() and name.isascii()
                if (tool.get("annotations") or {}).get("readOnlyHint") is True and valid:
                    self._names[name] = tool["name"]
                    definitions.append({"type": "function", "function": {
                        "name": name, "description": str(tool.get("description", ""))[:2000],
                        "parameters": tool["inputSchema"],
                    }})
                    if len(definitions) == MCP_MAX_TOOLS:
                        return definitions
            cursor = page.get("nextCursor")
            if not cursor:
                break
        return definitions

    def call(self, name: str, arguments: object) -> tuple[str, bool]:
        """Return a tool's text and whether it failed. Only tools offered by connect() can be called."""
        if name not in self._names:
            raise RemoteError("Unknown tool.")
        result = self._request("tools/call", {"name": self._names[name], "arguments": arguments})
        parts = []
        for item in result.get("content") or []:
            text = item.get("text", (item.get("resource") or {}).get("text"))
            parts.append(text if isinstance(text, str) else f"[{item.get('type')} content omitted]")
        text = "\n".join(parts)
        if len(text) > MCP_MAX_RESULT_CHARS:
            text = text[:MCP_MAX_RESULT_CHARS] + f"\n[{len(text) - MCP_MAX_RESULT_CHARS} more characters omitted]"
        return text, result.get("isError") is True

    def _request(self, method: str, params: dict) -> dict:
        self._id += 1
        reply = self._post({"id": self._id, "method": method, "params": params})
        if not isinstance(reply.get("result"), dict):
            error = reply.get("error")
            detail = error.get("message") if isinstance(error, dict) else None
            raise RemoteError(f"the MCP server refused {method}: {str(detail)[:300]}")
        return reply["result"]

    def _post(self, message: dict) -> dict:
        """Send a message. A request is answered by plain JSON or by an event stream that ends with the reply."""
        deadline = monotonic() + MCP_TIMEOUT
        with post(body={"jsonrpc": "2.0", **message}, headers=self._headers, **self._send) as response:
            if session := response.headers.get("Mcp-Session-Id"):
                self._headers["Mcp-Session-Id"] = session
            if "id" not in message:
                return {}
            if response.headers.get_content_type() != "text/event-stream":
                return parse_object(response.read(MAX_REPLY_BYTES + 1))
            size, data = 0, b""
            while line := response.readline(MAX_REPLY_BYTES + 1):
                size += len(line)
                if size > MAX_REPLY_BYTES or monotonic() > deadline:
                    raise RemoteError("the MCP server's reply is too large or too slow")
                if line.startswith(b"data:"):
                    data += line[5:]
                elif not line.strip() and data.strip():
                    reply, data = parse_object(data), b""
                    if reply.get("id") == message["id"] and "method" not in reply:
                        return reply
        raise RemoteError("the MCP server ended its reply early")
