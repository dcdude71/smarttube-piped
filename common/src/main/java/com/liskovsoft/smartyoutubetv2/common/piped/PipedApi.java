package com.liskovsoft.smartyoutubetv2.common.piped;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal client for the parts of the Piped API used by subscription sync.
 * Uses only Android's built-in HttpURLConnection and org.json, so it doesn't depend on
 * SmartTube's own network stack (keeps the fork independent of upstream changes).
 */
final class PipedApi {
    private static final int TIMEOUT_MS = 20_000;

    static final class Channel {
        final String id;
        final String name;
        final String avatarUrl;

        Channel(String id, String name, String avatarUrl) {
            this.id = id;
            this.name = name;
            this.avatarUrl = avatarUrl;
        }
    }

    /** Thrown when the server answers with an error (bad login, expired token...). */
    static final class PipedException extends IOException {
        final boolean authError;

        PipedException(String message, boolean authError) {
            super(message);
            this.authError = authError;
        }
    }

    private final String mApiUrl;
    private final String mToken;

    PipedApi(String apiUrl, String token) {
        mApiUrl = normalizeUrl(apiUrl);
        mToken = token;
    }

    /** Logs in and returns the session token. */
    static String login(String apiUrl, String username, String password) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("username", username);
            body.put("password", password);
        } catch (JSONException e) {
            throw new IOException(e);
        }

        String response = new PipedApi(apiUrl, null).request("POST", "/login", body);

        try {
            return new JSONObject(response).getString("token");
        } catch (JSONException e) {
            throw new IOException("Unexpected login answer: " + shorten(response));
        }
    }

    List<Channel> getSubscriptions() throws IOException {
        String response = request("GET", "/subscriptions", null);
        List<Channel> result = new ArrayList<>();

        try {
            JSONArray array = new JSONArray(response);
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.getJSONObject(i);
                String url = item.optString("url"); // "/channel/UC..."
                String id = url.substring(url.lastIndexOf('/') + 1);
                if (!id.isEmpty()) {
                    result.add(new Channel(id, item.optString("name", null), item.optString("avatar", null)));
                }
            }
        } catch (JSONException e) {
            throw new IOException("Unexpected subscriptions answer: " + shorten(response));
        }

        return result;
    }

    void subscribe(String channelId) throws IOException {
        request("POST", "/subscribe", channelBody(channelId));
    }

    void unsubscribe(String channelId) throws IOException {
        request("POST", "/unsubscribe", channelBody(channelId));
    }

    static String normalizeUrl(String url) {
        if (url == null) {
            return "";
        }
        url = url.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        if (!url.isEmpty() && !url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://" + url;
        }
        return url;
    }

    private static JSONObject channelBody(String channelId) throws IOException {
        try {
            return new JSONObject().put("channelId", channelId);
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    private String request(String method, String path, JSONObject body) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(mApiUrl + path).openConnection();
        try {
            connection.setRequestMethod(method);
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setRequestProperty("Accept", "application/json");
            if (mToken != null) {
                connection.setRequestProperty("Authorization", mToken);
            }
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(bytes);
                }
            }

            int code = connection.getResponseCode();
            InputStream in = code < 400 ? connection.getInputStream() : connection.getErrorStream();
            String response = in != null ? readAll(in) : "";

            // Piped reports errors as {"error": "..."}, sometimes with a 200 status
            String error = findError(response);
            if (code >= 400 || error != null) {
                boolean authError = code == 401 || code == 403
                        || (error != null && error.toLowerCase().contains("authenticat"));
                throw new PipedException(error != null ? error : "HTTP " + code + " " + shorten(response), authError);
            }

            return response;
        } finally {
            connection.disconnect();
        }
    }

    private static String findError(String response) {
        String trimmed = response.trim();
        if (!trimmed.startsWith("{")) {
            return null;
        }
        try {
            JSONObject json = new JSONObject(trimmed);
            return json.has("error") ? json.optString("error") : null;
        } catch (JSONException e) {
            return null;
        }
    }

    private static String readAll(InputStream in) throws IOException {
        try (InputStream input = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toString("UTF-8");
        }
    }

    private static String shorten(String text) {
        return text.length() > 120 ? text.substring(0, 120) + "…" : text;
    }
}
