"""Define the file tools and bind their session handlers."""

from collections.abc import Callable, Mapping
from typing import Optional

from tools import MAX_OFFSET, ReadResult, SearchResult


READ_TOOL = {
    "name": "read",
    "description": (
        "Read up to 30 KiB from a file in the approved log directory. "
        "Use next_offset to read the next page. A null next_offset means end of file."
    ),
}
READ_INPUT_SCHEMA = {
    "type": "object",
    "properties": {
        "path": {"type": "string", "description": "File path relative to the approved log directory."},
        "offset": {
            "type": "integer", "minimum": 0, "maximum": MAX_OFFSET,
            "description": (
                "Exact zero-based byte offset. To follow up on a search hit, copy its offset unchanged. "
                "To start at an earlier line, use an earlier search hit."
            ),
        },
    },
    "required": ["path"],
    "additionalProperties": False,
}
SEARCH_TOOL = {
    "name": "search_logs",
    "description": (
        "Find log lines matching a case-sensitive Python regular expression. Search a file or recurse over a directory. "
        "Use '.' to discover evidence anywhere in the approved log directory. Each hit has a path, line number, "
        "byte offset for read, and an excerpt. Up to 50 matches are listed one by one. If there are more, lines that "
        "differ only in words with digits are shown once with their count, and matches_per_file shows where they are. "
        "If complete is false, the note says what is missing: narrow the path or pattern to continue."
    ),
}
SEARCH_INPUT_SCHEMA = {
    "type": "object",
    "properties": {
        "query": {"type": "string", "description": "Nonempty, single-line Python regular expression."},
        "path": {"type": "string", "description": "Root-relative file or directory path, or '.' for the root."},
        "newest_first": {
            "type": "boolean",
            "description": "List and prefer the last matches of the most recently written files, instead of the first.",
        },
    },
    "required": ["query", "path"],
    "additionalProperties": False,
}
FILE_TOOLS = ((READ_TOOL, READ_INPUT_SCHEMA), (SEARCH_TOOL, SEARCH_INPUT_SCHEMA))
ToolHandler = Callable[..., ReadResult | SearchResult]


class ToolRegistry:
    """Call the handlers of the tools registered with this session."""

    def __init__(self, handlers: Optional[Mapping[str, ToolHandler]] = None):
        self._handlers = dict(handlers or {})

    def invoke(self, name: str, *args) -> ReadResult | SearchResult:
        handler = self._handlers.get(name)
        if handler is None:
            raise ValueError("Tool is unavailable in this session.")
        return handler(*args)
