package com.liskovsoft.smartyoutubetv2.common.piped;

import android.content.SharedPreferences;
import android.text.TextUtils;

import androidx.annotation.Nullable;

import com.liskovsoft.mediaserviceinterfaces.data.ItemGroup;
import com.liskovsoft.mediaserviceinterfaces.data.ItemGroup.Item;
import com.liskovsoft.youtubeapi.channelgroups.models.ItemImpl;
import com.liskovsoft.youtubeapi.playlistgroups.PlaylistGroupServiceImpl;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Two-way sync between SmartTube's local playlists (used when no Google account is signed in)
 * and the Piped account's playlists.
 *
 * Same idea as the subscription sync: a three-way merge against the state after the last
 * successful sync (the snapshot), done twice: for the playlists themselves (create, rename,
 * delete) and for the videos inside each playlist. The snapshot pairs each TV playlist with its
 * Piped playlist by id; playlists not paired yet are matched by name, and a first match only
 * merges, never deletes. Video order is not synced: new videos go to the top on the TV (as
 * SmartTube does) and to the end in Piped (the only place Piped can add them).
 */
final class PipedPlaylistSync {
    private static final String KEY_SNAPSHOT = "playlist_snapshot";
    /** Ids of playlists created in SmartTube; saved YouTube playlists have longer YouTube ids. */
    private static final int LOCAL_PLAYLIST_ID_LENGTH = 12;

    static final class Result {
        int playlists;
        int fromPiped; // playlists created, renamed or deleted on the TV, and videos added/removed
        int toPiped;
    }

    /** One synced pair, as it was after the last successful sync. */
    private static final class Pair {
        final String localId;
        final String remoteId;
        final String name;
        final Set<String> videos;

        Pair(String localId, String remoteId, String name, Set<String> videos) {
            this.localId = localId;
            this.remoteId = remoteId;
            this.name = name;
            this.videos = videos;
        }
    }

    private final SharedPreferences mPrefs;

    PipedPlaylistSync(SharedPreferences prefs) {
        mPrefs = prefs;
    }

    /** Forgets all pairs (new account): the next sync matches by name and only merges. */
    void reset() {
        mPrefs.edit().remove(KEY_SNAPSHOT).apply();
    }

    Result sync(PipedApi api) throws IOException {
        Result result = new Result();
        List<Pair> newSnapshot = new ArrayList<>();

        Map<String, ItemGroup> local = new HashMap<>();
        for (ItemGroup group : getLocalPlaylists()) {
            local.put(group.getId(), group);
        }
        Map<String, PipedApi.Playlist> remote = new HashMap<>();
        for (PipedApi.Playlist playlist : api.getPlaylists()) {
            remote.put(playlist.id, playlist);
        }

        Set<String> pairedLocal = new HashSet<>();
        Set<String> pairedRemote = new HashSet<>();

        // 1. Playlists synced before
        for (Pair pair : readSnapshot()) {
            ItemGroup localGroup = local.get(pair.localId);
            PipedApi.Playlist remoteList = remote.get(pair.remoteId);
            pairedLocal.add(pair.localId);
            pairedRemote.add(pair.remoteId);

            if (localGroup == null && remoteList == null) {
                continue; // deleted on both sides
            }
            if (localGroup == null) { // deleted on the TV
                api.deletePlaylist(pair.remoteId);
                result.toPiped++;
                continue;
            }
            if (remoteList == null) { // deleted in Piped
                PlaylistGroupServiceImpl.removePlaylistGroup(pair.localId);
                result.fromPiped++;
                continue;
            }

            // Renamed: Piped wins when both sides renamed it
            String name = pair.name;
            if (!TextUtils.equals(remoteList.name, pair.name)) {
                name = remoteList.name;
                if (!TextUtils.equals(localGroup.getTitle(), name)) {
                    PlaylistGroupServiceImpl.renamePlaylistGroup(localGroup, name);
                    localGroup = PlaylistGroupServiceImpl.findPlaylistGroup(pair.localId);
                    result.fromPiped++;
                }
            } else if (!TextUtils.equals(localGroup.getTitle(), pair.name)) {
                name = localGroup.getTitle();
                api.renamePlaylist(pair.remoteId, name);
                result.toPiped++;
            }

            Set<String> videos = syncVideos(api, localGroup, pair.remoteId, pair.videos, result);
            newSnapshot.add(new Pair(pair.localId, pair.remoteId, name, videos));
        }

        // 2. TV playlists not paired yet: match a Piped playlist by name, or create it in Piped
        Map<String, PipedApi.Playlist> unpairedRemoteByName = new HashMap<>();
        for (PipedApi.Playlist playlist : remote.values()) {
            if (!pairedRemote.contains(playlist.id) && !unpairedRemoteByName.containsKey(playlist.name)) {
                unpairedRemoteByName.put(playlist.name, playlist);
            }
        }
        for (ItemGroup localGroup : getLocalPlaylists()) {
            if (pairedLocal.contains(localGroup.getId())) {
                continue;
            }
            PipedApi.Playlist match = unpairedRemoteByName.remove(localGroup.getTitle());
            String remoteId;
            if (match != null) {
                remoteId = match.id;
            } else {
                remoteId = api.createPlaylist(localGroup.getTitle());
                result.toPiped++;
            }
            pairedRemote.add(remoteId);
            // Empty base: a first match only merges
            Set<String> videos = syncVideos(api, localGroup, remoteId, Collections.emptySet(), result);
            newSnapshot.add(new Pair(localGroup.getId(), remoteId, localGroup.getTitle(), videos));
        }

        // 3. Piped playlists still not paired: create them on the TV
        for (PipedApi.Playlist remoteList : remote.values()) {
            if (pairedRemote.contains(remoteList.id)) {
                continue;
            }
            ItemGroup localGroup = PlaylistGroupServiceImpl.createPlaylistGroup(remoteList.name, null, Collections.emptyList());
            PlaylistGroupServiceImpl.addPlaylistGroup(localGroup);
            result.fromPiped++;
            Set<String> videos = syncVideos(api, localGroup, remoteList.id, Collections.emptySet(), result);
            newSnapshot.add(new Pair(localGroup.getId(), remoteList.id, remoteList.name, videos));
        }

        // Written only after every call succeeded. A failed sync is redone next time; whatever it
        // already changed is then seen on both sides and matched again by name.
        writeSnapshot(newSnapshot);

        result.playlists = newSnapshot.size();
        return result;
    }

    /** Three-way merge of one playlist's videos. Returns the merged set of video ids. */
    private static Set<String> syncVideos(PipedApi api, ItemGroup localGroup, String remoteId, Set<String> base,
                                          Result result) throws IOException {
        List<PipedApi.Video> remoteVideos = api.getPlaylistVideos(remoteId);
        Map<String, PipedApi.Video> remoteById = new HashMap<>();
        List<String> remoteOrder = new ArrayList<>();
        for (PipedApi.Video video : remoteVideos) {
            remoteById.put(video.id, video);
            remoteOrder.add(video.id);
        }
        Set<String> remote = remoteById.keySet();
        Set<String> local = videoIds(localGroup);
        Set<String> merged = new LinkedHashSet<>(base);

        // Added on the TV -> add in Piped (one call)
        List<String> toAdd = new ArrayList<>();
        for (String id : local) {
            if (!base.contains(id)) {
                if (!remote.contains(id)) {
                    toAdd.add(id);
                }
                merged.add(id);
            }
        }
        // Reversed: the TV lists newest first, Piped appends, so Piped ends up newest last too
        Collections.reverse(toAdd);
        api.addToPlaylist(remoteId, toAdd);
        result.toPiped += toAdd.size();

        // Added in Piped -> add on the TV, oldest first so the newest ends up on top
        for (String id : remoteOrder) {
            if (!base.contains(id)) {
                if (!local.contains(id)) {
                    localGroup.add(createItem(remoteById.get(id)));
                    result.fromPiped++;
                }
                merged.add(id);
            }
        }

        // Removed on the TV -> remove in Piped, by position, from the end so positions stay valid
        List<Integer> toRemove = new ArrayList<>();
        for (String id : base) {
            if (!local.contains(id)) {
                for (int i = 0; i < remoteOrder.size(); i++) {
                    if (remoteOrder.get(i).equals(id)) {
                        toRemove.add(i);
                    }
                }
                merged.remove(id);
            }
        }
        Collections.sort(toRemove, Collections.reverseOrder());
        for (int index : toRemove) {
            api.removeFromPlaylist(remoteId, index);
        }
        result.toPiped += toRemove.size();

        // Removed in Piped -> remove on the TV
        for (String id : base) {
            if (!remote.contains(id)) {
                if (local.contains(id)) {
                    localGroup.remove(id);
                    result.fromPiped++;
                }
                merged.remove(id);
            }
        }

        return merged;
    }

    /** True when the TV's playlists differ from the last synced state. */
    boolean hasLocalChanges() {
        String snapshot = mPrefs.getString(KEY_SNAPSHOT, null);
        List<ItemGroup> playlists = getLocalPlaylists();
        if (snapshot == null) {
            return !playlists.isEmpty();
        }
        Map<String, Pair> pairs = new HashMap<>();
        for (Pair pair : readSnapshot()) {
            pairs.put(pair.localId, pair);
        }
        if (pairs.size() != playlists.size()) {
            return true;
        }
        for (ItemGroup group : playlists) {
            Pair pair = pairs.get(group.getId());
            if (pair == null || !TextUtils.equals(pair.name, group.getTitle()) || !pair.videos.equals(videoIds(group))) {
                return true;
            }
        }
        return false;
    }

    /** The TV's own playlists: SmartTube keeps saved YouTube playlists (bookmarks) in the same list. */
    private static List<ItemGroup> getLocalPlaylists() {
        List<ItemGroup> result = new ArrayList<>();
        for (ItemGroup group : PlaylistGroupServiceImpl.getPlaylistGroups()) {
            if (group.getId() != null && group.getId().length() == LOCAL_PLAYLIST_ID_LENGTH && group.getTitle() != null) {
                result.add(group);
            }
        }
        return result;
    }

    private static Set<String> videoIds(ItemGroup group) {
        Set<String> ids = new LinkedHashSet<>();
        for (Item item : group.getItems()) {
            if (item.getVideoId() != null) {
                ids.add(item.getVideoId());
            }
        }
        return ids;
    }

    private static Item createItem(PipedApi.Video video) {
        return new ItemImpl(video.channelId, video.title, "https://i.ytimg.com/vi/" + video.id + "/mqdefault.jpg",
                video.id, video.uploader, formatDuration(video.durationSeconds), -1);
    }

    @Nullable
    private static String formatDuration(long seconds) {
        if (seconds <= 0) {
            return null;
        }
        long h = seconds / 3600;
        long m = (seconds % 3600) / 60;
        long s = seconds % 60;
        return h > 0 ? String.format("%d:%02d:%02d", h, m, s) : String.format("%d:%02d", m, s);
    }

    private List<Pair> readSnapshot() {
        List<Pair> result = new ArrayList<>();
        String value = mPrefs.getString(KEY_SNAPSHOT, null);
        if (value == null) {
            return result;
        }
        try {
            JSONArray array = new JSONArray(value);
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.getJSONObject(i);
                Set<String> videos = new LinkedHashSet<>();
                JSONArray videoArray = item.getJSONArray("videos");
                for (int j = 0; j < videoArray.length(); j++) {
                    videos.add(videoArray.getString(j));
                }
                result.add(new Pair(item.getString("local"), item.getString("remote"), item.getString("name"), videos));
            }
        } catch (JSONException e) {
            return new ArrayList<>(); // unreadable: behave like a first sync (merge only)
        }
        return result;
    }

    private void writeSnapshot(List<Pair> pairs) {
        JSONArray array = new JSONArray();
        try {
            for (Pair pair : pairs) {
                array.put(new JSONObject()
                        .put("local", pair.localId)
                        .put("remote", pair.remoteId)
                        .put("name", pair.name)
                        .put("videos", new JSONArray(pair.videos)));
            }
        } catch (JSONException e) {
            return;
        }
        mPrefs.edit().putString(KEY_SNAPSHOT, array.toString()).apply();
    }
}
