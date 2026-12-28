package io.jenkins.plugins.ailoganalyzer;

import hudson.Extension;
import hudson.ExtensionList;
import hudson.Util;
import hudson.util.Secret;
import jenkins.model.GlobalConfiguration;
import net.sf.json.JSONObject;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.StaplerRequest2;

/** Global settings for the model and the optional MCP server. */
@Extension
public final class ModelConfiguration extends GlobalConfiguration {

    private String url;
    private String model;
    private Secret apiKey;
    private String mcpUrl;
    private Secret mcpToken;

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

    @Override
    public boolean configure(StaplerRequest2 req, JSONObject json) {
        req.bindJSON(this, json);
        save();
        return true;
    }
}
