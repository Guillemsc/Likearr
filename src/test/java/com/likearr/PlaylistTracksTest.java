package com.likearr;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.likearr.jellyfin.JellyfinClient;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PlaylistTracksTest {
    @Test void excludesStandardAndCustomExploPlaylists() {
        assertTrue(PlaylistTracks.excluded("Weekly-Exploration-Week30", ""));
        assertTrue(PlaylistTracks.excluded("  DAILY_JAMS  ", ""));
        assertTrue(PlaylistTracks.excluded("Explo Discovery", ""));
        assertTrue(PlaylistTracks.excluded("My Custom Mix - January", "My Custom Mix"));
        assertFalse(PlaylistTracks.excluded("Road Trip", ""));
        assertFalse(PlaylistTracks.excluded("Exploration", ""));
    }

    @Test void discoversPersonalMembershipsAndTransfersWithoutDuplicates() throws Exception {
        List<ObjectNode> roadTrip = new ArrayList<>(List.of(item("before"), item("old"), item("after")));
        List<ObjectNode> gym = new ArrayList<>(List.of(item("old"), item("new")));
        List<ObjectNode> rejectedMove = new ArrayList<>(List.of(item("before"), item("old"), item("after")));
        List<ObjectNode> ignoredMove = new ArrayList<>(List.of(item("before"), item("old"), item("after")));
        Map<String, List<ObjectNode>> playlists = Map.of(
                "road", roadTrip, "gym", gym, "rejected", rejectedMove, "ignored", ignoredMove);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getQuery();
            String method = exchange.getRequestMethod();
            JsonNode response = null;
            int status = 200;
            if (path.equals("/Users")) {
                response = Likearr.JSON.valueToTree(List.of(Map.of("Id", "user", "Name", "tester")));
            } else if (path.equals("/Users/user/Items")) {
                response = page(List.of(
                        Map.of("Id", "road", "Name", "Road Trip"),
                        Map.of("Id", "gym", "Name", "Gym"),
                        Map.of("Id", "rejected", "Name", "Rejected Move"),
                        Map.of("Id", "ignored", "Name", "Ignored Move"),
                        Map.of("Id", "generated", "Name", "Weekly-Exploration-Week30")));
            } else if (path.startsWith("/Playlists/") && playlists.containsKey(path.split("/")[2])) {
                String playlistId = path.split("/")[2];
                List<ObjectNode> entries = playlists.get(playlistId);
                if (method.equals("GET")) {
                    response = page(entries);
                } else if (method.equals("POST") && path.endsWith("/Items")) {
                    if (query.contains("Ids=new")) entries.add(item("new"));
                    status = 204;
                } else if (method.equals("POST") && path.contains("/entry-new/Move/")) {
                    if (playlistId.equals("gym") || playlistId.equals("rejected")) {
                        status = 400;
                    } else {
                        if (!playlistId.equals("ignored")) {
                            int index = Integer.parseInt(path.substring(path.lastIndexOf('/') + 1));
                            entries.add(index, entries.removeLast());
                        }
                        status = 204;
                    }
                } else if (method.equals("DELETE") && query.contains("EntryIds=entry-old")) {
                    entries.removeIf(entry -> entry.path("Id").asText().equals("old"));
                    status = 204;
                } else status = 400;
            } else status = 404;

            byte[] body = response == null ? new byte[0] : Likearr.JSON.writeValueAsBytes(response);
            exchange.sendResponseHeaders(status, response == null ? -1 : body.length);
            if (response != null) exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            JellyfinClient client = new JellyfinClient("http://127.0.0.1:" + server.getAddress().getPort(), "test", "tester");
            var scan = PlaylistTracks.discover(client);
            assertEquals(java.util.Set.of("generated"), scan.excludedPlaylists());
            var discovered = scan.tracks();
            assertEquals(playlists.keySet(), discovered.get("old").playlists());
            assertTrue(PlaylistTracks.transfer(client, "road", "old", "new"));
            assertTrue(PlaylistTracks.transfer(client, "gym", "old", "new"));
            assertFalse(PlaylistTracks.transfer(client, "rejected", "old", "new"));
            assertFalse(PlaylistTracks.transfer(client, "ignored", "old", "new"));
            for (String id : playlists.keySet()) assertTrue(PlaylistTracks.transfer(client, id, "old", "new"));
            assertEquals(List.of("before", "new", "after"), roadTrip.stream().map(x -> x.path("Id").asText()).toList());
            assertEquals(List.of("new"), gym.stream().map(x -> x.path("Id").asText()).toList());
            assertEquals(List.of("before", "after", "new"), rejectedMove.stream().map(x -> x.path("Id").asText()).toList());
            assertEquals(List.of("before", "after", "new"), ignoredMove.stream().map(x -> x.path("Id").asText()).toList());
            assertThrows(java.io.IOException.class, () -> PlaylistTracks.transfer(client, "gym", "new", "missing"));
            assertEquals(List.of("new"), gym.stream().map(x -> x.path("Id").asText()).toList());
        } finally {
            server.stop(0);
        }
    }

    private static ObjectNode item(String id) {
        return Likearr.JSON.createObjectNode().put("Id", id).put("Type", "Audio").put("PlaylistItemId", "entry-" + id);
    }

    private static JsonNode page(List<?> entries) {
        return Likearr.JSON.valueToTree(Map.of("Items", entries, "TotalRecordCount", entries.size()));
    }
}
