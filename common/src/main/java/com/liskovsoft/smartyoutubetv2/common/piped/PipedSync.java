package com.liskovsoft.smartyoutubetv2.common.piped;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.liskovsoft.mediaserviceinterfaces.data.ItemGroup;
import com.liskovsoft.mediaserviceinterfaces.data.ItemGroup.Item;
import com.liskovsoft.smartyoutubetv2.common.R;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.service.VideoStateService;
import com.liskovsoft.youtubeapi.channelgroups.ChannelGroupServiceImpl;

import java.io.IOException;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Two-way sync between SmartTube's local subscriptions and playlists (used when no Google account
 * is signed in) and a Piped account. Playlists are handled by {@link PipedPlaylistSync}.
 *
 * Works as a three-way merge: the local list, the Piped list and the list as it was after the
 * last successful sync ("snapshot"). Whatever was added or removed on one side since the snapshot
 * is applied to the other side. The first sync merges both lists without removing anything.
 *
 * Runs at app start, every {@link #INTERVAL_MINUTES} minutes while the app is running, and within
 * {@link #LOCAL_CHECK_SECONDS} seconds of a subscription or playlist change on the TV.
 */
public final class PipedSync {
    private static final String TAG = "PipedSync";
    private static final String PREFS_NAME = "piped_sync";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_API_URL = "api_url";
    private static final String KEY_USERNAME = "username";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_SNAPSHOT = "snapshot";
    private static final String KEY_LAST_SYNC = "last_sync";
    private static final String KEY_LAST_RESULT = "last_result";
    private static final long INTERVAL_MINUTES = 30;
    private static final long LOCAL_CHECK_SECONDS = 60;
    private static final long FIRST_CHECK_SECONDS = 15;
    private static final long LEAVE_DELAY_SECONDS = 3; // lets the player save its last position first

    public interface Callback {
        void onResult(String message);
    }

    @SuppressLint("StaticFieldLeak") // application context only
    private static PipedSync sInstance;

    private final Context mContext;
    private final SharedPreferences mPrefs;
    private final ScheduledExecutorService mExecutor = Executors.newSingleThreadScheduledExecutor();
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final PipedPlaylistSync mPlaylistSync;
    private final PipedHistorySync mHistorySync;
    private boolean mStarted;

    private PipedSync(Context context) {
        mContext = context.getApplicationContext();
        mPrefs = mContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        mPlaylistSync = new PipedPlaylistSync(mPrefs);
        mHistorySync = new PipedHistorySync(mPrefs);
    }

    public static synchronized PipedSync instance(Context context) {
        if (sInstance == null) {
            sInstance = new PipedSync(context);
        }
        return sInstance;
    }

    /** Called once at app start: syncs now and then periodically. Does nothing until set up. */
    public synchronized void start() {
        if (mStarted) {
            return;
        }
        mStarted = true;
        PipedThemes.enableSectionOnce(mContext, mPrefs);
        mExecutor.scheduleWithFixedDelay(() -> {
            if (isEnabled() && isLoggedIn()) {
                String result = syncSafely();
                Log.d(TAG, result);
            }
        }, 10, INTERVAL_MINUTES * 60, TimeUnit.SECONDS);

        // Push TV-side changes quickly: a cheap local check every minute, syncing only on a change
        mExecutor.scheduleWithFixedDelay(() -> {
            try {
                if (isEnabled() && isLoggedIn() && hasLocalChanges()) {
                    Log.d(TAG, syncSafely());
                }
                if (isEnabled() && isLoggedIn()) {
                    pushHistory();
                }
            } catch (Exception e) {
                Log.e(TAG, "Local change check failed", e);
            }
        }, FIRST_CHECK_SECONDS, LOCAL_CHECK_SECONDS, TimeUnit.SECONDS);

        // Leaving a screen (closing the player, leaving the app): send history now, while the network is
        // still allowed. Once the TV sleeps, Android blocks the app's network until it is opened again.
        if (mContext instanceof Application) {
            ((Application) mContext).registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityPaused(@NonNull Activity activity) {
                    mExecutor.schedule(() -> {
                        if (isEnabled() && isLoggedIn()) {
                            pushHistory();
                        }
                    }, LEAVE_DELAY_SECONDS, TimeUnit.SECONDS);
                }

                @Override
                public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {
                }

                @Override
                public void onActivityStarted(@NonNull Activity activity) {
                }

                @Override
                public void onActivityResumed(@NonNull Activity activity) {
                }

                @Override
                public void onActivityStopped(@NonNull Activity activity) {
                }

                @Override
                public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {
                }

                @Override
                public void onActivityDestroyed(@NonNull Activity activity) {
                }
            });
        }
    }

    public void syncNow(Callback callback) {
        mExecutor.execute(() -> post(callback, syncSafely()));
    }

    public void login(String apiUrl, String username, String password, Callback callback) {
        mExecutor.execute(() -> {
            String message;
            try {
                String token = PipedApi.login(apiUrl, username, password);
                mPrefs.edit()
                        .putString(KEY_API_URL, PipedApi.normalizeUrl(apiUrl))
                        .putString(KEY_USERNAME, username)
                        .putString(KEY_TOKEN, token)
                        .putBoolean(KEY_ENABLED, true)
                        .remove(KEY_SNAPSHOT) // new account: first sync merges, never deletes
                        .apply();
                mPlaylistSync.reset();
                message = mContext.getString(R.string.piped_login_ok, username) + "\n" + syncSafely();
            } catch (IOException e) {
                message = mContext.getString(R.string.piped_login_failed, e.getMessage());
            }
            post(callback, message);
        });
    }

    public void logout() {
        mPrefs.edit()
                .remove(KEY_TOKEN)
                .remove(KEY_SNAPSHOT)
                .remove(KEY_LAST_SYNC)
                .remove(KEY_LAST_RESULT)
                .apply();
        mPlaylistSync.reset();
        mHistorySync.forget();
    }

    public boolean isEnabled() {
        return mPrefs.getBoolean(KEY_ENABLED, false);
    }

    public void setEnabled(boolean enabled) {
        mPrefs.edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    /** A client with the saved login, or null when not logged in. */
    PipedApi api() {
        return isLoggedIn() ? new PipedApi(getApiUrl(), mPrefs.getString(KEY_TOKEN, null)) : null;
    }

    public boolean isLoggedIn() {
        return !TextUtils.isEmpty(mPrefs.getString(KEY_TOKEN, null));
    }

    @Nullable
    public String getApiUrl() {
        return mPrefs.getString(KEY_API_URL, null);
    }

    @Nullable
    public String getUsername() {
        return mPrefs.getString(KEY_USERNAME, null);
    }

    /** Human-readable status: last sync time and result. */
    public String getStatus() {
        long lastSync = mPrefs.getLong(KEY_LAST_SYNC, 0);
        String lastResult = mPrefs.getString(KEY_LAST_RESULT, null);
        if (lastSync == 0 || lastResult == null) {
            return mContext.getString(R.string.piped_never_synced);
        }
        String time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(lastSync));
        return time + ": " + lastResult;
    }

    private String syncSafely() {
        String result;
        try {
            result = sync();
        } catch (PipedApi.PipedException e) {
            result = e.authError
                    ? mContext.getString(R.string.piped_sync_auth_error)
                    : mContext.getString(R.string.piped_sync_failed, e.getMessage());
        } catch (Exception e) { // network errors, unexpected answers: never crash the app
            Log.e(TAG, "Sync failed", e);
            result = mContext.getString(R.string.piped_sync_failed, e.getMessage());
        }
        mPrefs.edit()
                .putLong(KEY_LAST_SYNC, System.currentTimeMillis())
                .putString(KEY_LAST_RESULT, result)
                .apply();
        return result;
    }

    private synchronized String sync() throws IOException {
        if (!isLoggedIn()) {
            return mContext.getString(R.string.piped_not_logged_in);
        }

        PipedApi api = new PipedApi(getApiUrl(), mPrefs.getString(KEY_TOKEN, null));
        ItemGroup localGroup = getLocalSubscriptions();
        Set<String> local = channelIds(localGroup);

        Map<String, PipedApi.Channel> remoteChannels = new HashMap<>();
        for (PipedApi.Channel channel : api.getSubscriptions()) {
            remoteChannels.put(channel.id, channel);
        }
        Set<String> remote = remoteChannels.keySet();

        Set<String> snapshot = readSnapshot(); // null on the first sync
        Set<String> base = snapshot != null ? snapshot : new HashSet<>();
        Set<String> result = new HashSet<>(base);

        int pushed = 0;
        int pulled = 0;
        int removedHere = 0;
        int removedThere = 0;

        // Added on the TV -> subscribe on Piped
        for (String id : local) {
            if (!base.contains(id)) {
                if (!remote.contains(id)) {
                    api.subscribe(id);
                    pushed++;
                }
                result.add(id);
            }
        }

        // Added on Piped -> subscribe on the TV
        for (String id : remote) {
            if (!base.contains(id)) {
                if (!local.contains(id)) {
                    PipedApi.Channel channel = remoteChannels.get(id);
                    localGroup.add(createItem(id, channel.name, channel.avatarUrl));
                    pulled++;
                }
                result.add(id);
            }
        }

        if (snapshot != null) {
            // Removed on the TV -> unsubscribe on Piped
            for (String id : snapshot) {
                if (!local.contains(id)) {
                    if (remote.contains(id)) {
                        api.unsubscribe(id);
                        removedThere++;
                    }
                    result.remove(id);
                }
            }

            // Removed on Piped -> unsubscribe on the TV
            for (String id : snapshot) {
                if (!remote.contains(id)) {
                    if (local.contains(id)) {
                        localGroup.remove(id);
                        removedHere++;
                    }
                    result.remove(id);
                }
            }
        }

        // Written only after every call succeeded: a failed sync is simply redone next time
        writeSnapshot(result);

        String message = mContext.getString(R.string.piped_sync_ok, result.size(), pulled, removedHere, pushed, removedThere);

        // Playlists: a failure there doesn't undo the subscription sync above
        try {
            PipedPlaylistSync.Result playlists = mPlaylistSync.sync(api);
            message += "\n" + mContext.getString(R.string.piped_playlist_sync_ok,
                    playlists.playlists, playlists.fromPiped, playlists.toPiped);
        } catch (PipedApi.PipedException e) {
            if (e.authError) {
                throw e;
            }
            message += "\n" + mContext.getString(R.string.piped_playlist_sync_failed, e.getMessage());
        } catch (Exception e) {
            Log.e(TAG, "Playlist sync failed", e);
            message += "\n" + mContext.getString(R.string.piped_playlist_sync_failed, e.getMessage());
        }

        // Watch history, one way: a failure there doesn't undo the syncs above
        try {
            int sent = mHistorySync.push(api, getLocalStates());
            message += "\n" + mContext.getString(R.string.piped_history_sync_ok, sent);
        } catch (PipedApi.PipedException e) {
            if (e.authError) {
                throw e;
            }
            message += "\n" + mContext.getString(R.string.piped_history_sync_failed, e.getMessage());
        } catch (Exception e) {
            Log.e(TAG, "History sync failed", e);
            message += "\n" + mContext.getString(R.string.piped_history_sync_failed, e.getMessage());
        }

        return message;
    }

    /** Sends new watch history, if any, without the rest of the sync. */
    private synchronized void pushHistory() {
        List<VideoStateService.State> states = getLocalStates();
        if (!mHistorySync.hasChanges(states)) {
            return;
        }
        try {
            int sent = mHistorySync.push(new PipedApi(getApiUrl(), mPrefs.getString(KEY_TOKEN, null)), states);
            Log.d(TAG, "History: " + sent + " sent");
        } catch (Exception e) { // retried at the next check
            Log.e(TAG, "History push failed", e);
        }
    }

    private List<VideoStateService.State> getLocalStates() {
        try {
            return new ArrayList<>(VideoStateService.instance(mContext).getStates());
        } catch (RuntimeException e) { // the list changed while being copied: try again next time
            return new ArrayList<>();
        }
    }

    /** True when the TV's subscriptions or playlists differ from the last synced state. */
    private boolean hasLocalChanges() {
        Set<String> snapshot = readSnapshot();
        return snapshot == null || !snapshot.equals(channelIds(getLocalSubscriptions())) || mPlaylistSync.hasLocalChanges();
    }

    private static Set<String> channelIds(ItemGroup group) {
        Set<String> ids = new HashSet<>();
        for (Item item : group.getItems()) {
            if (item.getChannelId() != null) {
                ids.add(item.getChannelId());
            }
        }
        return ids;
    }

    /**
     * SmartTube's local "Subscriptions" channel group (created if missing).
     * The only place that uses an internal class of MediaServiceCore: the public interface can't
     * create the group with its fixed id.
     */
    private static ItemGroup getLocalSubscriptions() {
        return ChannelGroupServiceImpl.INSTANCE.getSubscribedChannelGroup();
    }

    private static Item createItem(String channelId, String title, String iconUrl) {
        return ChannelGroupServiceImpl.INSTANCE.createChannel(channelId, title, iconUrl);
    }

    @Nullable
    private Set<String> readSnapshot() {
        String value = mPrefs.getString(KEY_SNAPSHOT, null);
        if (value == null) {
            return null;
        }
        Set<String> result = new HashSet<>();
        if (!value.isEmpty()) {
            result.addAll(Arrays.asList(value.split(",")));
        }
        return result;
    }

    private void writeSnapshot(Set<String> ids) {
        mPrefs.edit().putString(KEY_SNAPSHOT, TextUtils.join(",", ids)).apply();
    }

    private void post(@Nullable Callback callback, String message) {
        if (callback != null) {
            mMainHandler.post(() -> callback.onResult(message));
        }
    }
}
