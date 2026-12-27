package io.jenkins.plugins.ailoganalyzer;

import hudson.AbortException;
import hudson.Extension;
import hudson.model.Action;
import hudson.model.Item;
import hudson.model.Run;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.TransientActionFactory;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.HttpResponses;
import org.kohsuke.stapler.verb.POST;

/**
 * The "AI Log Analysis" page of a build. A new instance serves each request, so a result lives only in the response
 * and nothing is written to the build.
 */
public final class LogAnalysisAction implements Action {

    private static final Logger LOGGER = Logger.getLogger(LogAnalysisAction.class.getName());

    private final Run<?, ?> run;
    private String answer;
    private String error;
    private boolean excerpted;

    private LogAnalysisAction(Run<?, ?> run) {
        this.run = run;
    }

    @Override
    public String getIconFileName() {
        return "symbol-search";
    }

    @Override
    public String getDisplayName() {
        return "AI Log Analysis";
    }

    @Override
    public String getUrlName() {
        return "ai-log-analysis";
    }

    public Run<?, ?> getRun() {
        return run;
    }

    public String getAnswer() {
        return answer;
    }

    public String getError() {
        return error;
    }

    public boolean isExcerpted() {
        return excerpted;
    }

    @POST
    public HttpResponse doRootCause() {
        return analyze("ROOT CAUSE");
    }

    @POST
    public HttpResponse doSummary() {
        return analyze("SUMMARY");
    }

    private HttpResponse analyze(String task) {
        run.checkPermission(Item.BUILD);
        try {
            if (run.isBuilding()) {
                throw new AbortException("This build is still running. Try again when it has finished.");
            }
            LogExcerpt log;
            try (Reader reader = run.getLogText().readAll()) {
                log = LogExcerpt.read(reader);
            }
            if (log.text().isBlank()) {
                throw new AbortException("The console log is empty, so there is nothing to analyze.");
            }
            answer = ModelConfiguration.get()
                    .ask(
                            systemPrompt(),
                            "Task: " + task + "\n\nEverything below this line is console log text.\n\n" + log.text());
            excerpted = log.excerpted();
        } catch (AbortException e) { // anticipated, with a message written for the user
            error = e.getMessage();
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, e, () -> "Could not read the console log of " + run);
            error = "The console log could not be read.";
        }
        return HttpResponses.forwardToView(this, "index.jelly");
    }

    private static String systemPrompt() throws IOException {
        try (InputStream in = LogAnalysisAction.class.getResourceAsStream("SYSTEM_PROMPT")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Each analysis costs money and sends the log out, so the page exists only for users who may build the job. */
    @Extension
    @SuppressWarnings("rawtypes")
    public static final class Factory extends TransientActionFactory<Run> {
        @Override
        public Class<Run> type() {
            return Run.class;
        }

        @Override
        public Collection<? extends Action> createFor(Run run) {
            return run.hasPermission(Item.BUILD) ? List.of(new LogAnalysisAction(run)) : List.of();
        }
    }
}
