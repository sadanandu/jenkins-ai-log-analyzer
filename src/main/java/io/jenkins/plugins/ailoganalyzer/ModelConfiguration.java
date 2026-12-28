package io.jenkins.plugins.ailoganalyzer;

import hudson.Extension;
import hudson.ExtensionList;
import hudson.Util;
import hudson.util.Secret;
import jenkins.model.GlobalConfiguration;
import net.sf.json.JSONObject;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.StaplerRequest2;

/** Global settings for the model, the log files to collect and the optional MCP server. */
@Extension
public final class ModelConfiguration extends GlobalConfiguration {

    private static final String DEFAULT_FILE_PATTERNS = "**/*.log, **/*.out, **/*.txt, **/logs/**";

    private String url;
    private String model;
    private Secret apiKey;
    private String mcpUrl;
    private Secret mcpToken;
    private boolean collectFiles = true;
    private String filePatterns; // null for the default

    public ModelConfiguration() {
        load();
    }

    static ModelConfiguration get() {
        return ExtensionList.lookupSingleton(ModelConfiguration.class);
    }

    public String getUrl() {
        return url;
    }

    @DataBoundSetter
    public void setUrl(String url) {
        this.url = Util.fixEmptyAndTrim(url);
    }

    public String getModel() {
        return model;
    }

    @DataBoundSetter
    public void setModel(String model) {
        this.model = Util.fixEmptyAndTrim(model);
    }

    public Secret getApiKey() {
        return apiKey;
    }

    @DataBoundSetter
    public void setApiKey(Secret apiKey) {
        this.apiKey = apiKey;
    }

    public String getMcpUrl() {
        return mcpUrl;
    }

    @DataBoundSetter
    public void setMcpUrl(String mcpUrl) {
        this.mcpUrl = Util.fixEmptyAndTrim(mcpUrl);
    }

    public Secret getMcpToken() {
        return mcpToken;
    }

    @DataBoundSetter
    public void setMcpToken(Secret mcpToken) {
        this.mcpToken = mcpToken;
    }

    public boolean isCollectFiles() {
        return collectFiles;
    }

    @DataBoundSetter
    public void setCollectFiles(boolean collectFiles) {
        this.collectFiles = collectFiles;
    }

    public String getFilePatterns() {
        return filePatterns == null ? DEFAULT_FILE_PATTERNS : filePatterns;
    }

    @DataBoundSetter
    public void setFilePatterns(String filePatterns) {
        String patterns = Util.fixEmptyAndTrim(filePatterns);
        this.filePatterns = DEFAULT_FILE_PATTERNS.equals(patterns) ? null : patterns;
    }

    @Override
    public boolean configure(StaplerRequest2 req, JSONObject json) {
        req.bindJSON(this, json);
        save();
        return true;
    }
}
