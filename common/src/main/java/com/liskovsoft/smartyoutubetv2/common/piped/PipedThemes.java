package com.liskovsoft.smartyoutubetv2.common.piped;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.Nullable;

import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup;
import com.liskovsoft.mediaserviceinterfaces.data.MediaItem;
import com.liskovsoft.sharedutils.helpers.MessageHelpers;
import com.liskovsoft.sharedutils.rx.RxHelper;
import com.liskovsoft.smartyoutubetv2.common.R;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.SimpleMediaItem;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.ui.UiOptionItem;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.AppDialogPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.BrowsePresenter;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.service.SidebarService;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.reactivex.Observable;

/**
 * "Proposed Categories" section: one row per viewing theme the themes service learned from the Piped
 * watch history (dcdude71/youtube-sync themes/), each with its suggested videos. Videos play through
 * SmartTube's normal player. The long-press menu of a video in the section can hide its theme.
 */
public final class PipedThemes {
    private static final String TAG = PipedThemes.class.getSimpleName();
    /** Sidebar section id. Upstream uses 0–22; ids under 100 are reserved for built-in sections. */
    public static final int SECTION_ID = 90;
    private static final String KEY_SECTION_ENABLED = "themes_section_enabled";

    /** Theme id by row title, from the last load, for "Hide this theme". */
    private static final Map<String, String> sThemeIds = new ConcurrentHashMap<>();

    private PipedThemes() {
    }

    /** Rows for the section; loads again each time the section is opened. */
    public static Observable<List<MediaGroup>> rowsObserve(Context context) {
        Context app = context.getApplicationContext();
        return RxHelper.fromCallable(() -> loadRows(app));
    }

    private static List<MediaGroup> loadRows(Context context) {
        PipedApi api = PipedSync.instance(context).api();
        if (api == null) {
            showMessage(context, context.getString(R.string.piped_themes_login));
            return Collections.emptyList();
        }

        try {
            JSONObject data = api.getThemes();
            JSONArray themes = data.optJSONArray("themes");
            List<MediaGroup> rows = new ArrayList<>();
            sThemeIds.clear();
            for (int i = 0; themes != null && i < themes.length(); i++) {
                JSONObject theme = themes.getJSONObject(i);
                List<MediaItem> items = new ArrayList<>();
                JSONArray videos = theme.optJSONArray("videos");
                for (int j = 0; videos != null && j < videos.length(); j++) {
                    MediaItem item = toMediaItem(videos.getJSONObject(j));
                    if (item != null) {
                        items.add(item);
                    }
                }
                String name = theme.optString("name");
                if (!items.isEmpty()) {
                    sThemeIds.put(name, theme.optString("id"));
                    rows.add(new ThemeGroup(name, items));
                }
            }
            if (rows.isEmpty()) {
                showMessage(context, context.getString(data.optBoolean("pending")
                        ? R.string.piped_themes_pending : R.string.piped_themes_none));
            }
            return rows;
        } catch (Exception e) {
            Log.e(TAG, "Loading themes failed: " + e.getMessage());
            showMessage(context, context.getString(R.string.piped_themes_failed, e.getMessage()));
            return Collections.emptyList();
        }
    }

    @Nullable
    private static MediaItem toMediaItem(JSONObject item) {
        String url = item.optString("url");
        int at = url.indexOf("v=");
        if (at < 0) {
            return null;
        }
        Video video = new Video();
        video.itemType = MediaItem.TYPE_VIDEO;
        video.videoId = url.substring(at + 2);
        video.title = item.optString("title");
        video.author = item.optString("uploaderName");
        String channelUrl = item.optString("uploaderUrl");
        if (channelUrl.startsWith("/channel/")) {
            video.channelId = channelUrl.substring("/channel/".length());
        }
        video.secondTitle = secondTitle(item);
        video.cardImageUrl = "https://i.ytimg.com/vi/" + video.videoId + "/hqdefault.jpg";
        video.badge = duration(item.optLong("duration", -1));
        return SimpleMediaItem.from(video);
    }

    private static String secondTitle(JSONObject item) {
        StringBuilder text = new StringBuilder(item.optString("uploaderName"));
        long views = item.optLong("views", -1);
        if (views >= 0) {
            text.append(" • ").append(shortNumber(views)).append(" views");
        }
        String uploaded = item.optString("uploadedDate");
        if (!uploaded.isEmpty() && !"null".equals(uploaded)) {
            text.append(" • ").append(uploaded);
        }
        return text.toString();
    }

    private static String shortNumber(long n) {
        if (n >= 1_000_000_000) return String.format(Locale.US, "%.1fB", n / 1e9).replace(".0B", "B");
        if (n >= 1_000_000) return String.format(Locale.US, "%.1fM", n / 1e6).replace(".0M", "M");
        if (n >= 1_000) return String.format(Locale.US, "%.0fK", n / 1e3);
        return String.valueOf(n);
    }

    @Nullable
    private static String duration(long seconds) {
        if (seconds <= 0) {
            return null;
        }
        long h = seconds / 3600, m = seconds / 60 % 60, s = seconds % 60;
        return h > 0 ? String.format(Locale.US, "%d:%02d:%02d", h, m, s) : String.format(Locale.US, "%d:%02d", m, s);
    }

    /** Adds "Hide this theme" to the long-press menu of a video shown in the section. */
    public static void appendHideButton(Context context, AppDialogPresenter dialog, Video video) {
        VideoGroup group = video != null ? video.getGroup() : null;
        if (group == null || group.getSection() == null || group.getSection().getId() != SECTION_ID) {
            return;
        }
        String themeId = sThemeIds.get(group.getTitle());
        if (themeId == null) {
            return;
        }
        Context app = context.getApplicationContext();
        dialog.appendSingleButton(UiOptionItem.from(
                app.getString(R.string.piped_themes_hide, group.getTitle()), option -> {
                    dialog.closeDialog();
                    new Thread(() -> hide(app, themeId), "piped-themes-hide").start();
                }));
    }

    private static void hide(Context context, String themeId) {
        PipedApi api = PipedSync.instance(context).api();
        try {
            if (api == null) {
                throw new IllegalStateException(context.getString(R.string.piped_not_logged_in));
            }
            api.hideTheme(themeId);
            new Handler(Looper.getMainLooper()).post(() -> {
                MessageHelpers.showMessage(context, context.getString(R.string.piped_themes_hidden));
                BrowsePresenter.instance(context).refresh(false);
            });
        } catch (Exception e) {
            Log.e(TAG, "Hiding theme failed: " + e.getMessage());
            showMessage(context, context.getString(R.string.piped_themes_failed, e.getMessage()));
        }
    }

    /** Puts the section in the sidebar once; after that the user decides in Settings. */
    static void enableSectionOnce(Context context, SharedPreferences prefs) {
        if (prefs.getBoolean(KEY_SECTION_ENABLED, false)) {
            return;
        }
        new Handler(Looper.getMainLooper()).post(() -> {
            SidebarService.instance(context).enableSection(SECTION_ID, true);
            prefs.edit().putBoolean(KEY_SECTION_ENABLED, true).apply();
        });
    }

    private static void showMessage(Context context, String message) {
        new Handler(Looper.getMainLooper()).post(() -> MessageHelpers.showMessage(context, message));
    }

    private static final class ThemeGroup implements MediaGroup {
        private final String mTitle;
        private final List<MediaItem> mItems;

        ThemeGroup(String title, List<MediaItem> items) {
            mTitle = title;
            mItems = items;
        }

        @Override
        public int getType() {
            return SECTION_ID;
        }

        @Override
        public List<MediaItem> getMediaItems() {
            return mItems;
        }

        @Override
        public String getTitle() {
            return mTitle;
        }

        @Override
        public String getChannelId() {
            return null;
        }

        @Override
        public String getParams() {
            return null;
        }

        @Override
        public String getReloadPageKey() {
            return null;
        }

        @Override
        public String getNextPageKey() {
            return null;
        }

        @Override
        public String getChannelUrl() {
            return null;
        }

        @Override
        public boolean isEmpty() {
            return mItems.isEmpty();
        }
    }
}
