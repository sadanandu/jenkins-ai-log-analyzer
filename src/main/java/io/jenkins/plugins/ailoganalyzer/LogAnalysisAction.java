package io.jenkins.plugins.ailoganalyzer;

import hudson.Extension;
import hudson.model.Action;
import hudson.model.Item;
import hudson.model.Run;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import jenkins.model.TransientActionFactory;
import net.sf.json.JSONException;
import net.sf.json.JSONObject;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.HttpResponses;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/** The "Analyze Logs" button of a finished build and its result page, which shows the files of {@link LogAnalysis}. */
public final class LogAnalysisAction implements Action {

    private final Run<?, ?> run;
    private final Path report;
    private final Path runLog;
    private final Path collection;

    private LogAnalysisAction(Run<?, ?> run) {
        this.run = run;
        report = LogAnalysis.directory(run).resolve(LogAnalysis.REPORT);
        runLog = LogAnalysis.directory(run).resolve(LogAnalysis.RUN_LOG);
        collection = LogAnalysis.directory(run).resolve(LogCollector.COLLECTION);
    }

    @Override
    public String getIconFileName() {
        return "symbol-robot plugin-ai-log-analyzer";
    }

    @Override
    public String getDisplayName() {
        return "Analyze Logs";
    }

    @Override
    public String getUrlName() {
        return "ai-log-analysis";
    }

    public Run<?, ?> getRun() {
        return run;
    }

    public boolean isRunning() {
        return LogAnalysis.isRunning(run);
    }

    /** The latest report, or null. A later analysis that fails leaves it in place. */
    public String getReport() throws IOException {
        return Files.exists(report) ? Files.readString(report) : null;
    }

    public String getRunLog() throws IOException {
        return Files.exists(runLog) ? Files.readString(runLog) : null;
    }

    /** Which log files were collected when the build ended, and which were skipped and why, or null. */
    public String getCollection() throws IOException {
        return Files.exists(collection) ? Files.readString(collection) : null;
    }

    /** Why the latest analysis has no report, or null. */
    public String getProblem() throws IOException {
        String log = getRunLog();
        if (log == null) {
            return null;
        }
        try {
            JSONObject last = JSONObject.fromObject(log.substring(log.stripTrailing().lastIndexOf('\n') + 1));
            if ("end".equals(last.optString("event"))) {
                return "completed".equals(last.optString("status")) ? null : last.optString("message");
            }
        } catch (JSONException e) {
            // cut off while it was being written
        }
        return "The analysis was interrupted, for example by a Jenkins restart.";
    }

    /** Starts an analysis, unless there is a report to show and the click did not come from its page. */
    @POST
    public HttpResponse doStart(@QueryParameter boolean again) throws IOException {
        run.checkPermission(Item.BUILD);
        if (again || !Files.exists(report)) {
            LogAnalysis.start(run);
        }
        return HttpResponses.redirectTo(".");
    }

    /** Each analysis costs money and sends the log out, so this exists only for users who may build the job. */
    @Extension
    @SuppressWarnings("rawtypes")
    public static final class Factory extends TransientActionFactory<Run> {
        @Override
        public Class<Run> type() {
            return Run.class;
        }

        @Override
        public Collection<? extends Action> createFor(Run run) {
            return run.isLogUpdated() || !run.hasPermission(Item.BUILD)
                    ? List.of()
                    : List.of(new LogAnalysisAction(run));
        }
    }
}
