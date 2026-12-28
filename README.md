# AI Log Analyzer for Jenkins

Adds one button, **Analyze Logs**, to every finished build. One click starts an AI model that searches and reads the build's console log and the log files that the build wrote in its workspace, and opens the page where its report will appear: the root cause of a failed build, or a summary of a successful one.

This is a fork of [LogAnalysisHarness](https://github.com/sadanandu/LogAnalysisHarness). The plugin starts the harness as a separate Python process, so the analysis never runs inside Jenkins itself. It uses no Python packages and no Java libraries beyond Jenkins. The Pipeline: API plugin (`workflow-api`) is optional and used only to find the workspaces of Pipeline builds.

- **Read-only.** The model gets the harness's two log tools, `read` and `search_logs`, and, if you configure an MCP server, the tools which that server marks as read-only.
- **Sandboxed.** The log tools run in [Anthropic Sandbox Runtime](https://github.com/anthropics/sandbox-runtime) (SRT), which can read only a temporary copy of this build's logs and has no network. If the sandbox cannot start, the analysis fails before anything is sent.
- **Persistent.** The report and a run log stay with the build, also after a restart.

## Requirements on the Jenkins controller

- Linux x86-64 or macOS, and Jenkins 2.555.3 or later. If the Pipeline: API plugin is installed, it must be version 1429.v7a_1b_efb_a_f7c5 or later.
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

### Log files from workspaces

When a build ends, the plugin copies the log files that it wrote in its workspaces into the build's directory. The model reads these copies, so a later build or a cleanup does not change the analysis. This works on agents, in Freestyle jobs, and in Pipelines with several workspaces, such as the `@2` folders of parallel branches. Only builds that end after the plugin was installed have such copies.

- **Collect log files from workspaces** turns this off. It is on by default.
- **Files to collect** holds Ant patterns, separated by commas. The default is `**/*.log, **/*.out, **/*.txt, **/logs/**`. Upper and lower case are the same.

Only files that were modified after the build started are collected. A file that keeps an older time, for example from an archive, counts as old. These are always skipped:

- symbolic links, and files that do not resolve inside the workspace
- `.env`, `.env.*`, `.git`, `.ssh`, `.aws`, `.codex`, `.netrc`, `.npmrc`, `.api_key` and `.log-analysis-harness`, and folders that end with `@tmp`, where Jenkins keeps temporary secrets
- keys and certificates, by their usual names and by a PEM header at the start
- binary files, that is with a zero byte near the start (this includes text in UTF-16), and empty files

| Limit | Value |
| --- | --- |
| Files for a build | 200. If there are more, the ones written last are kept. |
| Size of a file | 10 MiB. A larger file keeps its start and its end, with a line that says how much is missing. |
| Size for a build | 50 MiB. If the files are larger together, the largest ones are shortened further until all fit. |
| Time | One minute to search each workspace and one minute to copy. The build ends after that. |

The result page lists every collected file and every skipped one with the reason, up to 1,000 skipped files by name. The report starts with a line that says how many files were collected, skipped, and searched or read. A collection that fails is noted in the Jenkins system log and never changes the result of the build.

### Optional: source code through the GitHub MCP server

Set **MCP server URL** to one of these, and **MCP token** to a GitHub token:

- [Hosted by GitHub](https://github.com/github/github-mcp-server/blob/main/docs/remote-server.md): `https://api.githubcopilot.com/mcp/x/repos/readonly`
- Your own: run `github-mcp-server http --listen-host 127.0.0.1 --read-only --toolsets repos` and use `http://127.0.0.1:8082/`

Use a [fine-grained token](https://github.com/settings/personal-access-tokens/new) with only the **Contents: read** permission, for only the repositories that Jenkins builds. **Anyone who can build a job can print text in its log that makes the model read whatever this token can read, and see it in the report.**

The plugin looks for the server at the start of each analysis. If there is none, or it does not answer, only the logs are used and the report says so. "Available" means that the server answered, not that the token works: GitHub's server checks it only when a tool is called. The report says how many of these calls failed. Other MCP servers work too if they speak Streamable HTTP with the `initialize` handshake (protocol versions 2025-03-26 to 2025-11-25) and take a bearer token. MCP tools run on the MCP server and not in the sandbox.

## What leaves Jenkins

- **To the model server:** the build result, the names and sizes of the log files, the parts of the console log and of the collected files that the model reads, and everything that MCP tools return, such as source code. **Nothing of this is redacted.** Jenkins masks credentials only in the console log and **not in files**, so if a build writes a secret to a file that is collected, the model's provider may get it. Turn the collection off or narrow the patterns if your builds do that.
- **To the MCP server:** the arguments that the model chooses, which can contain text from the logs.

Nothing is sent until someone clicks. The API key and the token go only to their own servers. They are stored encrypted and reach the Python process through a pipe.

## What is stored

In `<build directory>/ai-log-analysis/`, which is deleted with the build:

- `logs/workspace/`: the collected files, up to 50 MiB for each build, under their paths in the workspace. If a build had several workspaces, each has its own folder.
- `collection.json`: which files were collected, and which were skipped and why.
- `report.txt`: the latest report.
- `run.jsonl`: for every analysis, who started it, the MCP status, each tool call with its arguments, whether a search was complete and how many lines matched, token usage, errors and how it ended.

Nothing else in Jenkins is changed. The button and the page need the **Job/Build** permission. The page can show text from workspace files, also to users without the **Job/Workspace** permission. If a build has a report, the button opens it. Click the button again on that page to replace the report.

## Limits

- An analysis can use 20 tool calls, about 300,000 characters of tool results (some 100,000 tokens) and 10 minutes. The Java system property `io.jenkins.plugins.ailoganalyzer.LogAnalysis.timeoutSeconds` changes the time. Two analyses run at once and others wait.
- Files that are deleted before the build ends, for example by a cleanup step, are lost. So are files on an agent that is gone by then.
- Files outside the workspaces are not collected.
- A Pipeline frees its workspaces before it ends. If another build of the job takes one over in that moment, its files can be mixed in.
- One search covers up to 64 MiB in 3 seconds, counts all matches and shows up to 50 of them. Beyond that, lines that differ only in words with digits are shown once with a count, and if that is not enough, lines that continue alike from the match are merged too and the rarest are shown. The report says how many searches were incomplete. The model can still miss something, and cannot cover a log of several hundred MB completely.
- The copy of the console log is split into files of 8 MiB. In all logs, lines over 16,000 characters are split too, and a carriage return starts a new line. Line numbers in a report can therefore differ from the console or the original file.
- The temporary copy needs as much disk space as the logs. It can be left behind in the temporary directory if Jenkins is killed while it is being written.
- An analysis that a restart interrupts is not resumed.
- Python uses the certificates of the operating system, not the Java trust store. The Jenkins proxy settings apply.
- The model can be wrong. Check its answer against the logs.
