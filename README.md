# AI Log Analyzer for Jenkins

Adds one button, **Analyze Logs**, to every finished build. One click starts an AI model that searches and reads the build's console log, and opens the page where its report will appear: the root cause of a failed build, or a summary of a successful one.

This is a fork of [LogAnalysisHarness](https://github.com/sadanandu/LogAnalysisHarness). The plugin starts the harness as a separate Python process, so the analysis never runs inside Jenkins itself. It uses no Python packages and no Java libraries beyond Jenkins.

- **Read-only.** The model gets the harness's two log tools, `read` and `search_logs`, and, if you configure an MCP server, the tools which that server marks as read-only.
- **Sandboxed.** The log tools run in [Anthropic Sandbox Runtime](https://github.com/anthropics/sandbox-runtime) (SRT), which can read only a temporary copy of this one log and has no network. If the sandbox cannot start, the analysis fails before anything is sent.
- **Persistent.** The report and a run log stay with the build, also after a restart.

## Requirements on the Jenkins controller

- Linux x86-64 or macOS, and Jenkins 2.555.3 or later.
- Python 3.10 or later, as `python3` on the `PATH` of Jenkins.
- On macOS with Python from python.org, run `Install Certificates.command` from its folder in Applications once, or HTTPS connections fail.
- Node.js 22.12.0 or later and SRT 0.0.84: `sudo npm install -g @anthropic-ai/sandbox-runtime@0.0.84`
- On Linux: `sudo apt-get install bubblewrap socat ripgrep`, and user namespaces for unprivileged accounts. Ubuntu 24.04 restricts these. The [SRT README](https://github.com/anthropics/sandbox-runtime#platform-specific-dependencies) explains what to change.
- A Jenkins that itself runs in a container without extra privileges usually cannot start the sandbox. This plugin then fails and does not fall back.

SRT and Node are found in `/usr/bin`, `/bin`, `/usr/local/bin` and `/opt/homebrew/bin`. For other places, set `LOG_ANALYSIS_SRT`, `LOG_ANALYSIS_NODE` or `LOG_ANALYSIS_PYTHON` to an absolute path in the environment of Jenkins.

## Build and install

You need JDK 21 and Maven 3.9.6 or later.

```sh
mvn verify     # tests, checks, and target/ai-log-analyzer.hpi
mvn hpi:run    # a throwaway Jenkins at http://localhost:8080/jenkins/
```

Install the `.hpi` under **Manage Jenkins > Plugins > Advanced settings > Deploy Plugin**. No restart is needed.

Tests of the Python part:

```sh
python3 src/test/python/run_linux_unittests.py    # on macOS: python3 -m unittest discover -s src/test/python
LOG_ANALYSIS_LIVE_SANDBOX=1 python3 -m unittest discover -s src/test/python -p test_sandbox_live.py
```

## Configure

Under **Manage Jenkins > System > AI Log Analyzer**, set the URL of a server with an OpenAI-compatible Chat Completions API, a model that supports tool calling and, if needed, an API key.

| Server | URL | Notes |
| --- | --- | --- |
| [OpenAI](https://developers.openai.com/api/docs/guides/migrate-to-responses) | `https://api.openai.com/v1/chat/completions` | GPT-6 Astra and GPT-6.1 Sol do not support tools on this API. From GPT-5.4 on, tools work only with reasoning off, which the plugin sets when the server asks for it. |
| [Anthropic](https://platform.claude.com/docs/en/cli-sdks-libraries/libraries/openai-sdk) | `https://api.anthropic.com/v1/chat/completions` | Anthropic describes it as mainly for testing and comparing models. |
| [Ollama](https://docs.ollama.com/api/openai-compatibility) | `http://localhost:11434/v1/chat/completions` | The default [context length](https://docs.ollama.com/context-length) can be as low as 4k tokens. To fit all tool results of a long analysis, use `OLLAMA_CONTEXT_LENGTH=128000 ollama serve` with a model that supports it. This needs much more memory. Ollama advises at least 64000 for agents. |

### Optional: source code through the GitHub MCP server

Set **MCP server URL** to one of these, and **MCP token** to a GitHub token:

- [Hosted by GitHub](https://github.com/github/github-mcp-server/blob/main/docs/remote-server.md): `https://api.githubcopilot.com/mcp/x/repos/readonly`
- Your own: run `github-mcp-server http --listen-host 127.0.0.1 --read-only --toolsets repos` and use `http://127.0.0.1:8082/`

Use a [fine-grained token](https://github.com/settings/personal-access-tokens/new) with only the **Contents: read** permission, for only the repositories that Jenkins builds. **Anyone who can build a job can print text in its log that makes the model read whatever this token can read, and see it in the report.**

The plugin looks for the server at the start of each analysis. If there is none, or it does not answer, only the log is used and the report says so. "Available" means that the server answered, not that the token works: GitHub's server checks it only when a tool is called. The report says how many of these calls failed. Other MCP servers work too if they speak Streamable HTTP with the `initialize` handshake (protocol versions 2025-03-26 to 2025-11-25) and take a bearer token. MCP tools run on the MCP server and not in the sandbox.

## What leaves Jenkins

- **To the model server:** the build result, the parts of the log that the model reads, and everything that MCP tools return, such as source code. **The log is not redacted.** If a build prints a secret that Jenkins has not masked, the model may read it.
- **To the MCP server:** the arguments that the model chooses, which can contain text from the log.

Nothing is sent until someone clicks. The API key and the token go only to their own servers. They are stored encrypted and reach the Python process through a pipe.

## What is stored

Two files in `<build directory>/ai-log-analysis/`, which are deleted with the build:

- `report.txt`: the latest report.
- `run.jsonl`: for every analysis, who started it, the MCP status, each tool call with its arguments, token usage, errors and how it ended.

Nothing else in Jenkins is changed. The button and the page need the **Job/Build** permission. If a build has a report, the button opens it. Click the button again on that page to replace the report.

## Limits

- An analysis can use 20 tool calls, about 300,000 characters of tool results (some 100,000 tokens) and 10 minutes. The Java system property `io.jenkins.plugins.ailoganalyzer.LogAnalysis.timeoutSeconds` changes the time. Two analyses run at once and others wait.
- One search covers up to 64 MB and returns 50 matches. The model has to narrow its search in larger or noisier logs, and can miss something. It cannot cover a log of several hundred MB completely.
- The copy of the log is split into files of 8 MB, and lines over 16,000 characters are split too. Line numbers in a report can therefore differ from the console.
- The temporary copy needs as much disk space as the log. It can be left behind in the temporary directory if Jenkins is killed while it is being written.
- An analysis that a restart interrupts is not resumed.
- Python uses the certificates of the operating system, not the Java trust store. The Jenkins proxy settings apply.
- The model can be wrong. Check its answer against the log.
