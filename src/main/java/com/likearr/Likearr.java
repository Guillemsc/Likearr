package com.likearr;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.likearr.jellyfin.JellyfinClient;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

public final class Likearr {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Path MUSIC = Path.of(env("LIKEARR_MUSIC_ROOT", "/music")).toAbsolutePath().normalize();
    static final Path EXPLO = Path.of(env("LIKEARR_EXPLO_ROOT", MUSIC.resolve("Explo").toString())).toAbsolutePath().normalize();
    static final Path STATE = Path.of("/state/promote-favorites-pending.json");
    static final Path JELLYFIN_MUSIC = Path.of(env("LIKEARR_JELLYFIN_MUSIC_ROOT", "/media/Music")).normalize();
    final JellyfinClient jellyfin;
    final String user;
    final ArrayNode pending;

    static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    Likearr() throws Exception {
        jellyfin = new JellyfinClient(System.getenv("LIKEARR_JELLYFIN_URL"),
                System.getenv("LIKEARR_JELLYFIN_API_KEY"), System.getenv("LIKEARR_JELLYFIN_USERNAME"));
        user = jellyfin.userId();

        JsonNode state = Files.exists(STATE) ? JSON.readTree(STATE.toFile()) : JSON.createArrayNode();
        if (!(state instanceof ArrayNode)) throw new IllegalStateException("Invalid pending state");

        pending = (ArrayNode) state;
    }

    static String norm(String s) {
        return Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFKC).strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    static boolean safeComponent(String s) {
        return s != null &&
                !s.isBlank() &&
                !s.equals(".") &&
                !s.equals("..") &&
                !s.contains("/") &&
                !s.contains("\\") &&
                s.codePoints().noneMatch(c -> c < 32);
    }

    static Path hostPath(String raw) {
        Path p = Path.of(raw).normalize();
        return p.startsWith(JELLYFIN_MUSIC) ? MUSIC.resolve(JELLYFIN_MUSIC.relativize(p)).normalize() : p;
    }

    static String sha(Path p) throws Exception {
        MessageDigest d = MessageDigest.getInstance("SHA-256");

        try (InputStream in = Files.newInputStream(p)) {
            byte[] b = new byte[1024 * 1024];
            int n;
            while ((n = in.read(b)) != -1) d.update(b, 0, n);
        }

        return HexFormat.of().formatHex(d.digest());
    }

    void save() throws Exception {
        Files.createDirectories(STATE.getParent());
        Path tmp = Files.createTempFile(STATE.getParent(), ".pending-", ".json");

        try {
            try {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
            }

            JSON.writeValue(tmp.toFile(), pending);

            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                ch.force(true);
            }

            Files.move(tmp, STATE, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    void setPendingDetail(ObjectNode record, String detail) throws Exception {
        if (!detail.equals(record.path("pending_detail").asText())) {
            record.put("pending_detail", detail);
            save();
        }
    }

    boolean duplicate(JsonNode item) throws Exception {
        String title = norm(item.path("Name").asText());

        Set<String> artists = new HashSet<>();
        item.path("Artists").forEach(a -> artists.add(norm(a.asText())));
        artists.remove("");

        if (title.isEmpty() || artists.isEmpty())
            throw new IOException("Missing title or track artist; cannot check duplicates");

        for (JsonNode x : jellyfin.search(item.path("Name").asText())) {
            if (!norm(x.path("Name").asText()).equals(title)) continue;

            boolean artist = false;
            for (JsonNode a : x.path("Artists")) {
                if (artists.contains(norm(a.asText()))) artist = true;
            }

            if (!artist) continue;
            if (x.path("Path").asText().isBlank()) throw new IOException("Matching Jellyfin track has no path");

            Path p = hostPath(x.path("Path").asText());

            if (p.startsWith(MUSIC) && !p.startsWith(EXPLO)) {
                System.out.println("SKIP existing library track: " + p);
                return true;
            }
        }
        return false;
    }

    Path directory(Path parent, String component) throws IOException {
        if (!safeComponent(component)) throw new IOException("Unsafe or missing artist/album name");

        List<Path> matches;
        if (Files.isDirectory(parent)) try (Stream<Path> s = Files.list(parent)) {
            matches = s.filter(Files::isDirectory).filter(p -> norm(p.getFileName().toString()).equals(norm(component))).toList();
        }
        else matches = List.of();

        if (matches.size() > 1) throw new IOException("Ambiguous folder: " + component);

        Path result = matches.isEmpty() ? parent.resolve(component) : matches.getFirst();
        if (Files.isSymbolicLink(result)) throw new IOException("Symbolic link folder: " + result);

        return result;
    }

    void reconcile(PlaylistTracks.Discovery discovery, Set<String> favorites) throws Exception {
        for (JsonNode e : new ArrayList<>(toList(pending))) {
            if (!user.equals(e.path("user").asText())) continue;
            if (!e.hasNonNull("source_id")) {
                System.err.println("Legacy pending entry requires manual review: " + e.path("target").asText());
                continue;
            }

            Path source = Path.of(e.path("source").asText()).toAbsolutePath().normalize(), target = Path.of(e.path("target").asText()).toAbsolutePath().normalize();
            String hash = e.path("sha256").asText(), oldId = e.path("source_id").asText();

            if (!source.startsWith(EXPLO) || !target.startsWith(MUSIC) || target.startsWith(EXPLO) || oldId.isBlank() || hash.isBlank()) {
                System.err.println("Unsafe pending record; skipped");
                continue;
            }

            // Persist the original references before a library refresh can change them.
            ObjectNode record = (ObjectNode) e;
            boolean favorite = e.path("favorite").asBoolean(true) || favorites.contains(oldId);
            Set<String> playlists = new LinkedHashSet<>();
            e.path("playlists").forEach(p -> playlists.add(p.asText()));
            PlaylistTracks.Track track = discovery.tracks().get(oldId);
            if (track != null) playlists.addAll(track.playlists());
            playlists.removeAll(discovery.excludedPlaylists());
            record.put("favorite", favorite);
            ArrayNode savedPlaylists = record.putArray("playlists");
            playlists.forEach(savedPlaylists::add);
            save();

            if (Files.exists(source) && (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || !sha(source).equals(hash))) {
                System.err.println("Original changed: " + source);
                continue;
            }

            if (Files.exists(target) && (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || !sha(target).equals(hash))) {
                System.err.println("Destination differs: " + target);
                continue;
            }

            if (!Files.exists(target)) {
                setPendingDetail(record, "Waiting for a verified copy");
                if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
                    System.err.println("Both original and destination missing: " + target);
                    continue;
                }
                Files.createDirectories(target.getParent());
                boolean created = false;
                try {
                    try (InputStream in = Files.newInputStream(source); OutputStream out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                        created = true;
                        in.transferTo(out);
                    }
                    if (!sha(source).equals(hash) || !sha(target).equals(hash))
                        throw new IOException("Copy verification failed");
                } catch (Exception ex) {
                    if (created) Files.deleteIfExists(target);
                    throw ex;
                }

                System.out.println("Verified copy; original retained: " + target);
                Dashboard.record("copy", e.path("name").asText(), "Copy verified; waiting for Jellyfin");
                setPendingDetail(record, "Waiting for Jellyfin to index the copy");
                jellyfin.refreshLibrary();
            }

            List<JsonNode> matching = jellyfin.search(e.path("name").asText()).stream().filter(x -> !x.path("Path").asText().isBlank() && hostPath(x.path("Path").asText()).equals(target)).toList();

            if (matching.size() != 1) {
                setPendingDetail(record, "Waiting for Jellyfin to index the copy");
                System.out.println("PENDING Jellyfin indexing: " + target);
                continue;
            }

            String id = matching.getFirst().path("Id").asText();
            if (id.isBlank()) throw new IOException("New Jellyfin track missing ID: " + target);

            if (Files.exists(source) && !oldId.equals(id) && jellyfin.isFavorite(oldId)) {
                favorite = true;
                record.put("favorite", true);
                save();
            }
            if (favorite) {
                setPendingDetail(record, "Waiting for favorite transfer");
                jellyfin.setFavorite(id, true);
                if (!jellyfin.isFavorite(id)) {
                    System.err.println("New favorite not verified: " + target);
                    continue;
                }
            }

            if (!playlists.isEmpty()) setPendingDetail(record, "Waiting for playlist transfer");
            try {
                for (String playlistId : playlists) {
                    if (!PlaylistTracks.transfer(jellyfin, playlistId, oldId, id))
                        Dashboard.record("warning", e.path("name").asText(),
                                "Playlist membership verified; Jellyfin could not restore the original position");
                }
            } catch (IOException ex) {
                System.err.println("PENDING playlist transfer: " + target + ": " + ex.getMessage());
                setPendingDetail(record, "Playlist transfer could not be verified; retrying");
                continue;
            }

            setPendingDetail(record, "Verifying files and finishing move");
            if (Files.exists(source)) {
                if (!sha(source).equals(hash) || !sha(target).equals(hash)) {
                    System.err.println("Files changed, original retained: " + source);
                    continue;
                }
                if (favorite && !oldId.equals(id)) {
                    if (jellyfin.isFavorite(oldId))
                        jellyfin.setFavorite(oldId, false);
                    if (jellyfin.isFavorite(oldId)) {
                        System.err.println("Old favorite remains: " + source);
                        continue;
                    }
                }
                Files.delete(source);
            }

            pending.remove(indexOf(pending, e));
            save();

            System.out.println("MOVED and references verified: " + target);
            Dashboard.record("moved", e.path("name").asText(), "Moved and references verified");
        }
    }

    static List<JsonNode> toList(ArrayNode a) {
        List<JsonNode> list = new ArrayList<>();

        a.forEach(list::add);

        return list;
    }

    static int indexOf(ArrayNode a, JsonNode n) {
        for (int i = 0; i < a.size(); i++) {
            if (a.get(i) == n) return i;
        }
        throw new IllegalStateException();
    }

    int run(boolean apply) throws Exception {
        Map<String, JsonNode> candidates = new LinkedHashMap<>();
        int start = 0;
        while (true) {
            JsonNode result = jellyfin.favorites(start);
            JsonNode items = JellyfinClient.items(result);
            for (JsonNode item : items) candidates.put(item.path("Id").asText(), item);
            start += items.size();
            if (items.isEmpty() || start >= result.path("TotalRecordCount").asInt(start)) break;
        }
        Set<String> favorites = new HashSet<>(candidates.keySet());
        PlaylistTracks.Discovery discovery = PlaylistTracks.discover(jellyfin);
        discovery.tracks().forEach((id, track) -> candidates.putIfAbsent(id, track.item()));

        if (apply) {
            double cutoff = Instant.now().getEpochSecond() - 30.0 * 86400;
            for (JsonNode e : new ArrayList<>(toList(pending)))
                if (e.path("created_at").isNumber() && e.path("created_at").asDouble() > 0 && e.path("created_at").asDouble() <= cutoff) {
                    System.out.println("Expired pending record; music untouched: " + e.path("target").asText());
                    pending.remove(indexOf(pending, e));
                }
            if (Files.exists(STATE)) save();
            reconcile(discovery, favorites);
        }

        int found = 0, errors = 0, added = 0;
        Set<Path> seen = new HashSet<>();
        for (JsonNode item : candidates.values()) {
            String raw = item.path("Path").asText();
            if (raw.isBlank()) continue;

            Path source = hostPath(raw).toAbsolutePath().normalize();
            if (!source.startsWith(EXPLO) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) continue;

            Path real = source.toRealPath();
            if (!real.startsWith(EXPLO.toRealPath())) continue;

            source = real;
            if (!seen.add(source)) continue;
            found++;
            Path actualSource = source;

            if (toList(pending).stream().anyMatch(x -> actualSource.toString().equals(x.path("source").asText()))) {
                continue;
            }

            try {
                String artist = item.path("AlbumArtist").asText();
                if (artist.isBlank() && item.path("Artists").isArray() && !item.path("Artists").isEmpty()) {
                    artist = item.path("Artists").get(0).asText();
                }
                String album = item.path("Album").asText();
                if (!safeComponent(artist) || !safeComponent(album) || !safeComponent(source.getFileName().toString())) {
                    throw new IOException("Missing or unsafe artist/album");
                }
                if (duplicate(item)) continue;

                Path dir = directory(directory(MUSIC, artist), album);
                Path target = dir.resolve(source.getFileName()).normalize();
                if (Files.exists(target)) {
                    System.out.println("EXISTS: " + target);
                    continue;
                }

                System.out.println((apply ? "PLAN " : "WOULD MOVE ") + source + " -> " + target);
                if (apply) {
                    String sourceId = item.path("Id").asText();
                    if (sourceId.isBlank()) throw new IOException("Missing Jellyfin track ID");
                    String hash = sha(source);
                    ObjectNode e = pending.addObject();
                    e.put("source", source.toString());
                    e.put("target", target.toString());
                    e.put("name", item.path("Name").asText());
                    e.put("sha256", hash);
                    e.put("user", user);
                    e.put("source_id", sourceId);
                    e.put("favorite", favorites.contains(sourceId));
                    e.put("pending_detail", "Waiting for a verified copy");
                    ArrayNode playlists = e.putArray("playlists");
                    PlaylistTracks.Track track = discovery.tracks().get(sourceId);
                    if (track != null) track.playlists().forEach(playlists::add);
                    e.put("created_at", Instant.now().getEpochSecond());
                    save();
                    added++;
                }
            } catch (Exception ex) {
                errors++;
                System.err.println("ERROR " + source + ": " + ex.getMessage());
            }
        }

        if (apply && added > 0) reconcile(discovery, favorites);
        System.out.println("Saved tracks in Explo: " + found + "; new pending: " + added + "; errors: " + errors);

        return errors == 0 ? 0 : 1;
    }

    static LocalTime scheduledTime(String value) {
        if (!value.matches("\\d{2}:\\d{2}"))
            throw new IllegalArgumentException("LIKEARR_RUN_TIME must use 24-hour HH:mm format");
        try {
            return LocalTime.parse(value);
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("LIKEARR_RUN_TIME must be a valid 24-hour time (HH:mm)", e);
        }
    }

    static void scheduled() throws Exception {
        LocalTime runTime = scheduledTime(env("LIKEARR_RUN_TIME", "01:00"));
        System.out.println("Waiting for " + runTime + " local time.");
        LocalDate last = null;
        while (!Thread.currentThread().isInterrupted()) {
            ZonedDateTime now = ZonedDateTime.now();

            if (now.getHour() == runTime.getHour() && now.getMinute() == runTime.getMinute() && !now.toLocalDate().equals(last)) {
                last = now.toLocalDate();
                if (!RunCoordinator.start("Scheduled check"))
                    Dashboard.record("pending", "Scheduled check", "Skipped because another run is in progress");
            }
            Thread.sleep(5000);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            Dashboard.start();
            scheduled();
        } else if (args.length == 1 && (args[0].equals("--dry-run") || args[0].equals("--apply")))
            System.exit(RunCoordinator.once(args[0].equals("--apply")));
        else {
            System.err.println("Usage: java -jar likearr.jar [--dry-run|--apply]");
            System.exit(2);
        }
    }
}
