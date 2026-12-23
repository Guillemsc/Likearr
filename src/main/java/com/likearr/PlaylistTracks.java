package com.likearr;

import com.fasterxml.jackson.databind.JsonNode;
import com.likearr.jellyfin.JellyfinClient;
import java.io.IOException;
import java.util.*;

final class PlaylistTracks {
    private static final String DEFAULT_EXCLUSIONS =
            "Explo,Weekly Exploration,Weekly Jams,Daily Jams,Fresh Releases,On Repeat";

    record Track(JsonNode item, Set<String> playlists) {}
    record Discovery(Map<String, Track> tracks, Set<String> excludedPlaylists) {}

    static boolean excluded(String name, String extraNames) {
        String normalized = playlistName(name);
        for (String prefix : (DEFAULT_EXCLUSIONS + "," + extraNames).split(",")) {
            String value = playlistName(prefix);
            if (!value.isEmpty() && (normalized.equals(value) || normalized.startsWith(value + " "))) return true;
        }
        return false;
    }

    private static String playlistName(String name) {
        return Likearr.norm(name.replaceAll("[-_]+", " "));
    }

    static Discovery discover(JellyfinClient jellyfin) throws Exception {
        Map<String, Track> tracks = new LinkedHashMap<>();
        Set<String> excludedPlaylists = new HashSet<>();
        String extraNames = Likearr.env("LIKEARR_EXPLO_PLAYLIST_PREFIXES", "");
        for (JsonNode playlist : jellyfin.playlists()) {
            String playlistId = playlist.path("Id").asText();
            if (playlistId.isBlank()) throw new IOException("Playlist missing Jellyfin ID");
            if (excluded(playlist.path("Name").asText(), extraNames)) {
                excludedPlaylists.add(playlistId);
                continue;
            }
            for (JsonNode item : jellyfin.playlistItems(playlistId)) {
                if (!"Audio".equals(item.path("Type").asText())) continue;
                String id = item.path("Id").asText();
                if (id.isBlank()) throw new IOException("Playlist track missing Jellyfin ID");
                tracks.computeIfAbsent(id, key -> new Track(item, new LinkedHashSet<>())).playlists().add(playlistId);
            }
        }
        return new Discovery(tracks, excludedPlaylists);
    }

    static boolean transfer(JellyfinClient jellyfin, String playlistId, String oldId, String newId) throws Exception {
        List<JsonNode> entries = jellyfin.playlistItems(playlistId);
        if (indexOf(entries, newId) < 0) {
            jellyfin.addToPlaylist(playlistId, newId);
            entries = jellyfin.playlistItems(playlistId);
        }

        int newIndex = indexOf(entries, newId);
        if (newIndex < 0) throw new IOException("New playlist track not verified: " + playlistId);
        if (oldId.equals(newId)) return true;

        int oldIndex = indexOf(entries, oldId);
        boolean positionPreserved = true;
        // Removing the original will shift an immediately following replacement into its position.
        if (oldIndex >= 0 && newIndex > oldIndex + 1) {
            try {
                jellyfin.movePlaylistEntry(playlistId, entryId(entries.get(newIndex)), oldIndex);
            } catch (IOException ex) {
                System.err.println("Could not reorder playlist track: " + ex.getMessage());
            }
            entries = jellyfin.playlistItems(playlistId);
            newIndex = indexOf(entries, newId);
            oldIndex = indexOf(entries, oldId);
            if (newIndex < 0) throw new IOException("New playlist track not verified after reordering: " + playlistId);
            positionPreserved = oldIndex < 0 || newIndex <= oldIndex + 1;
        }

        List<String> oldEntries = new ArrayList<>();
        for (JsonNode entry : entries) {
            if (oldId.equals(entry.path("Id").asText())) oldEntries.add(entryId(entry));
        }
        if (!oldEntries.isEmpty()) jellyfin.removePlaylistEntries(playlistId, oldEntries);

        entries = jellyfin.playlistItems(playlistId);
        if (indexOf(entries, newId) < 0 || indexOf(entries, oldId) >= 0)
            throw new IOException("Playlist transfer not verified: " + playlistId);
        return positionPreserved;
    }

    private static int indexOf(List<JsonNode> items, String id) {
        for (int i = 0; i < items.size(); i++)
            if (id.equals(items.get(i).path("Id").asText())) return i;
        return -1;
    }

    private static String entryId(JsonNode entry) throws IOException {
        String id = entry.path("PlaylistItemId").asText();
        if (id.isBlank()) throw new IOException("Missing Jellyfin playlist entry ID");
        return id;
    }
}
