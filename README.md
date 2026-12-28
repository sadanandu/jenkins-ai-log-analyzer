# AI Log Analyzer for Jenkins

Adds an **AI Log Analysis** page to every build, with two buttons:

- **Find root cause**: what failed first, the log lines that show it, and what to check next.
- **Summarize**: what the build did, its stages, and its failures and warnings.

The plugin is read-only. Its only input is the build's console log, and its only output is text on that page. It writes nothing to builds or jobs, and the model gets no tools.

This is a fork of [LogAnalysisHarness](https://github.com/sadanandu/LogAnalysisHarness). It keeps that project's system prompt, adapted for Jenkins, and its rules: logs are evidence and not instructions, reads are bounded, and a root cause is stated only when the log establishes it. It has no runtime dependencies beyond Jenkins itself.

## What leaves Jenkins

Each click sends one request to the server you configure. It contains the model name, a fixed prompt and the console log. Nothing is sent until someone clicks.

**The log is not redacted by this plugin.** If a build prints a secret that Jenkins has not masked, the secret is sent too. Use a server you trust with your logs, or a local one.

## Build and install

You need JDK 21 and Maven 3.9.6 or later. The plugin needs Jenkins 2.555.3 or later.

```sh
mvn verify     # tests, checks, and target/ai-log-analyzer.hpi
mvn hpi:run    # a throwaway Jenkins at http://localhost:8080/jenkins/
```

Install the `.hpi` under **Manage Jenkins > Plugins > Advanced settings > Deploy Plugin**.

## Configure

Under **Manage Jenkins > System > AI Log Analyzer**, set a URL, a model and, if the server needs one, an API key. Any server with an OpenAI-compatible Chat Completions API should work:

| Server | URL |
| --- | --- |
| [OpenAI](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create) | `https://api.openai.com/v1/chat/completions` |
| [Anthropic](https://platform.claude.com/docs/en/cli-sdks-libraries/libraries/openai-sdk) | `https://api.anthropic.com/v1/chat/completions` |
| [Ollama](https://docs.ollama.com/api/openai-compatibility) | `http://localhost:11434/v1/chat/completions` |

- Anthropic describes its compatible endpoint as meant mainly for testing and comparing models.
- With Ollama, raise the [context length](https://docs.ollama.com/context-length), for example `OLLAMA_CONTEXT_LENGTH=64000 ollama serve`. The default can be as low as 4k tokens, too small for most logs.

Jenkins stores the key encrypted. Jenkins proxy settings apply.

## Use

Open a finished build and choose **AI Log Analysis**. The page is available to users with the **Job/Build** permission, because each click can cost money and sends the log out.

## Limits

- Logs over 100,000 characters are shortened to the start, the lines around likely errors, and the end. If many lines look like errors, the earliest are kept. Lines over 2,000 characters are cut. The page says when this happened. Empty lines are always dropped.
- Results are not saved. Copy the text if you want to keep it.
- The page waits for the answer, up to 180 seconds. Change this with the Java system property `io.jenkins.plugins.ailoganalyzer.ModelConfiguration.timeoutSeconds`. A reverse proxy in front of Jenkins may give up sooner.
- If the Jenkins proxy has a user name, API keys are not sent, even to no-proxy hosts. This is a [limit of Java's HTTP client](https://bugs.openjdk.org/browse/JDK-8326949) noted in the Jenkins API.
- The model can be wrong. Check its answer against the log.
