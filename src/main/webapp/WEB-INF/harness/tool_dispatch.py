"""Validate and dispatch file tools within the per-turn execution budget."""

import json

from file_sandbox import FileWorkerError
from tool_registry import READ_TOOL, SEARCH_TOOL, ToolRegistry
from tools import (
    MAX_REQUEST_BYTES, MAX_RESPONSE_BYTES, SEARCH_MAX_RESPONSE_BYTES, path_parts, search_pattern, validate_offset,
)


MAX_TOOL_CALLS = 20


def _unique_keys(pairs: list[tuple[str, object]]) -> dict:
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError("File tool arguments contain duplicate keys.")
    return obj


class ToolTurn:
    """Count and execute tool calls for one answer, independent of the provider."""

    def __init__(self, registry: ToolRegistry):
        self.registry = registry
        self.calls = 0

    @property
    def exhausted(self) -> bool:
        return self.calls >= MAX_TOOL_CALLS

    def run(self, name: str, arguments: object) -> tuple[str, bool]:
        if self.exhausted:
            raise RuntimeError("The model returned tool calls while tools were disabled.")
        self.calls += 1
        return self._run(name, arguments)

    def _run(self, name: str, arguments: object) -> tuple[str, bool]:
        searching = name == SEARCH_TOOL["name"]
        try:
            if name not in (READ_TOOL["name"], SEARCH_TOOL["name"]):
                raise ValueError("Unknown tool.")
            if isinstance(arguments, str):
                if len(arguments) > MAX_REQUEST_BYTES or len(arguments.encode("utf-8")) > MAX_REQUEST_BYTES:
                    raise ValueError("File tool arguments exceed their byte limit.")
                arguments = json.loads(arguments, object_pairs_hook=_unique_keys)
            if searching:
                if not isinstance(arguments, dict) or arguments.keys() - {"newest_first"} != {"query", "path"}:
                    raise ValueError("Provide a search query and a root-relative path.")
                path, query, newest_first = arguments["path"], arguments["query"], arguments.get("newest_first", False)
                if type(newest_first) is not bool:
                    raise ValueError("newest_first must be true or false.")
                path_parts(path, allow_directory=True)
                search_pattern(query)
                result = self.registry.invoke(name, query, path, newest_first)
                limit = SEARCH_MAX_RESPONSE_BYTES
            else:
                if not isinstance(arguments, dict) or arguments.keys() - {"path", "offset"}:
                    raise ValueError("Provide a path and an optional byte offset.")
                path, offset = arguments.get("path"), arguments.get("offset", 0)
                path_parts(path)
                validate_offset(offset)
                result = self.registry.invoke(name, path, offset)
                limit = MAX_RESPONSE_BYTES

            output = json.dumps(result, separators=(",", ":"))
            if len(output) > limit:
                raise FileWorkerError("File tool output exceeds its byte limit.")
            return output, False
        except (json.JSONDecodeError, UnicodeError, RecursionError):
            error = "Invalid JSON arguments."
        except (ValueError, FileWorkerError) as exc:
            error = str(exc)
        result = {"error": error}
        return json.dumps(result), True
