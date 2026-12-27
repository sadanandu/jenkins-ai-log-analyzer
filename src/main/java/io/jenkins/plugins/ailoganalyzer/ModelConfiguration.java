package io.jenkins.plugins.ailoganalyzer;

import hudson.AbortException;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.ProxyConfiguration;
import hudson.Util;
import hudson.util.Secret;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.GlobalConfiguration;
import jenkins.util.SystemProperties;
import net.sf.json.JSONArray;
import net.sf.json.JSONException;
import net.sf.json.JSONObject;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.StaplerRequest2;

/** Global settings for the model, and the one request that is made to it. */
@Extension
public final class ModelConfiguration extends GlobalConfiguration {

    private static final Logger LOGGER = Logger.getLogger(ModelConfiguration.class.getName());

    private String url;
    private String model;
    private Secret apiKey;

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

    @Override
    public boolean configure(StaplerRequest2 req, JSONObject json) {
        req.bindJSON(this, json);
        save();
        return true;
    }

    /**
     * Sends one Chat Completions request, without tools, so that text is all the model can return.
     *
     * @throws AbortException with a message that is safe to show to any user
     */
    String ask(String systemPrompt, String userPrompt) throws AbortException {
        if (url == null || model == null) {
            throw new AbortException("AI Log Analyzer is not configured. "
                    + "An administrator must set its URL and model under Manage Jenkins > System.");
        }
        HttpRequest request;
        try {
            HttpRequest.Builder builder = ProxyConfiguration.newHttpRequestBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody(model, systemPrompt, userPrompt)));
            String key = Secret.toString(apiKey).trim();
            if (!key.isEmpty()) {
                builder.header("Authorization", "Bearer " + key);
            }
            request = builder.build();
        } catch (IllegalArgumentException e) { // not logged: the message can contain the key
            throw new AbortException("The configured URL or API key is not valid.");
        }
        int timeout = SystemProperties.getInteger(ModelConfiguration.class.getName() + ".timeoutSeconds", 180);
        // HTTP/1.1, because some local model servers mishandle the HTTP/2 upgrade that Java offers over plain HTTP.
        HttpClient client = ProxyConfiguration.newHttpClientBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        try {
            // Waiting on the future bounds the whole exchange. HttpRequest's own timeout stops at the headers.
            HttpResponse<String> response = client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                    .get(timeout, TimeUnit.SECONDS);
            return parse(response.statusCode(), response.body());
        } catch (TimeoutException e) {
            throw new AbortException("The model did not answer within " + timeout + " seconds.");
        } catch (ExecutionException e) {
            LOGGER.warning(() -> "Could not reach the model: " + e.getCause());
            throw new AbortException("Could not reach the model. The Jenkins system log has the reason.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AbortException("The analysis was interrupted.");
        } finally {
            client.shutdownNow();
        }
    }

    static String requestBody(String model, String systemPrompt, String userPrompt) {
        JSONArray messages = new JSONArray();
        messages.add(new JSONObject().element("role", "system").element("content", systemPrompt));
        messages.add(new JSONObject().element("role", "user").element("content", userPrompt));
        return new JSONObject()
                .element("model", model)
                .element("messages", messages)
                .toString();
    }

    static String parse(int status, String body) throws AbortException {
        if (status != 200) {
            throw new AbortException("The model server returned HTTP " + status + " instead of an answer. "
                    + "If this continues, ask an administrator to check the URL, model name, API key and usage limits.");
        }
        try {
            JSONObject choice = JSONObject.fromObject(body).getJSONArray("choices").getJSONObject(0);
            if (choice.getJSONObject("message").get("content") instanceof String content && !content.isBlank()) {
                return "length".equals(choice.optString("finish_reason"))
                        ? content + "\n\n[The model reached its output limit, so this answer is incomplete.]"
                        : content;
            }
        } catch (JSONException | IndexOutOfBoundsException e) {
            LOGGER.log(Level.FINE, "Unexpected response", e);
        }
        throw new AbortException("The model server returned a response without an answer.");
    }
}
