package com.liskovsoft.smartyoutubetv2.common.piped;

import android.content.SharedPreferences;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.service.VideoStateService;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Iterator;
import java.util.List;

/**
 * Sends what is watched on the TV to Piped's watch history (POST /history), one way.
 * It reads SmartTube's own list of video states, so no upstream code is changed: a state that is new,
 * or whose position moved, since it was last sent is sent again.
 */
final class PipedHistorySync {
    private static final String KEY_SENT = "history_sent"; // {"videoId": position in seconds, ...}
    private static final long MIN_POSITION_MS = 10_000; // a video opened by mistake is not history
    private static final long MOVED_SECONDS = 30;
    private static final int MAX_SENT = 1000;
    private static final int MAX_PER_REQUEST = 200;

    private final SharedPreferences mPrefs;

    PipedHistorySync(SharedPreferences prefs) {
        mPrefs = prefs;
    }

    /** Sends the new or changed entries and returns how many were sent. */
    int push(PipedApi api, List<VideoStateService.State> states) throws IOException {
        JSONObject sent = readSent();
        JSONArray entries = new JSONArray();
        long now = System.currentTimeMillis();

        try {
            // SmartTube keeps its states oldest first; entries sent together are spaced a second apart in that
            // order, so they keep it in the history (SmartTube doesn't store when a video was watched).
            int index = 0;
            for (VideoStateService.State state : states) {
                index++;
                Video video = state.video;
                if (video == null || video.videoId == null || state.positionMs < MIN_POSITION_MS) {
                    continue;
                }
                long position = state.positionMs / 1000;
                if (sent.has(video.videoId) && Math.abs(sent.getLong(video.videoId) - position) < MOVED_SECONDS) {
                    continue;
                }
                entries.put(toEntry(video, state, position, now - (states.size() - index) * 1000L));
                if (entries.length() >= MAX_PER_REQUEST) {
                    break;
                }
            }

            if (entries.length() == 0) {
                return 0;
            }

            api.addHistory(entries);

            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                sent.remove(entry.getString("videoId")); // re-added last, so the oldest are trimmed first
                sent.put(entry.getString("videoId"), entry.getLong("currentTime"));
            }
            trim(sent);
        } catch (JSONException e) {
            throw new IOException(e);
        }

        mPrefs.edit().putString(KEY_SENT, sent.toString()).apply();
        return entries.length();
    }

    /** True when some state would be sent. Cheap: no network. */
    boolean hasChanges(List<VideoStateService.State> states) {
        JSONObject sent = readSent();
        for (VideoStateService.State state : states) {
            if (state.video == null || state.video.videoId == null || state.positionMs < MIN_POSITION_MS) {
                continue;
            }
            long position = state.positionMs / 1000;
            if (!sent.has(state.video.videoId)
                    || Math.abs(sent.optLong(state.video.videoId) - position) >= MOVED_SECONDS) {
                return true;
            }
        }
        return false;
    }

    void forget() {
        mPrefs.edit().remove(KEY_SENT).apply();
    }

    private static JSONObject toEntry(Video video, VideoStateService.State state, long position, long watchedAt)
            throws JSONException {
        JSONObject entry = new JSONObject()
                .put("videoId", video.videoId)
                .put("watchedAt", watchedAt)
                .put("currentTime", position);
        long durationMs = state.durationMs > 0 ? state.durationMs : video.getDurationMs();
        if (durationMs > 0) {
            entry.put("duration", durationMs / 1000);
        }
        String title = video.getTitle();
        if (title != null) {
            entry.put("title", title);
        }
        String author = video.getAuthor();
        if (author != null) {
            entry.put("uploaderName", author);
        }
        if (video.channelId != null) {
            entry.put("uploaderUrl", "/channel/" + video.channelId);
        }
        if (video.cardImageUrl != null) {
            entry.put("thumbnail", video.cardImageUrl);
        }
        return entry;
    }

    private JSONObject readSent() {
        try {
            return new JSONObject(mPrefs.getString(KEY_SENT, "{}"));
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static void trim(JSONObject sent) {
        int extra = sent.length() - MAX_SENT;
        Iterator<String> keys = sent.keys();
        while (extra > 0 && keys.hasNext()) {
            keys.next();
            keys.remove();
            extra--;
        }
    }
}
