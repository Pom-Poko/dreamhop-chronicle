import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jsoup.Jsoup;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.*;

public class DreamhopAnalyzer {

    private static final String BASE_URL =
            "https://dreamhop.bandcamp.com";

    private static final String API_URL =
            "https://bandcamp.com/api/mobile/22/";

    private static final String BAND_ID = "1127134630";

    private static final String LABEL_NAME = "Dreamhop Music";

    // 曲名の類似度判定基準
    private static final double SIMILARITY_THRESHOLD = 0.90;

    // 曲名の類似度判定に使用する最低文字数
    private static final int MIN_TITLE_LENGTH = 6;

    // 再生時間による判定基準（秒）
    private static final double HIGH_PROBABILITY_SECONDS = 1.0;
    private static final double CHECK_REQUIRED_SECONDS = 5.0;

    private static final ObjectMapper MAPPER =
            new ObjectMapper();

    private record Release(
            String id,
            String type,
            String title,
            String releaseDate
    ) {}

    private record Track(
            String album,
            String artist,
            String title,
            double duration,
            String url
    ) {}

    private record TrackInfo(
            String artist,
            String title
    ) {}

    public static void main(String[] args) {

        System.out.println("================================");
        System.out.println("DreamhopChronicle Start");
        System.out.println("================================");

        try {

            // 1. 全作品一覧を取得
            List<Release> releases = collectReleases();

            System.out.println(
                    "取得作品数: " + releases.size()
            );

            if (releases.isEmpty()) {
                throw new IOException(
                        "作品一覧を取得できませんでした"
                );
            }

            exportReleases(releases);

            // 2. 全作品のトラック情報を取得
            List<Track> tracks = new ArrayList<>();

            List<String> failures = new ArrayList<>();

            int count = 0;

            for (Release release : releases) {

                count++;

                System.out.println(
                        "[" + count + "/" + releases.size() +
                                "] " + release.title()
                );

                try {

                    List<Track> result =
                            collectTracks(release);

                    if (result.isEmpty()) {

                        failures.add(
                                release.title() + " : トラック情報なし"
                        );

                    } else {

                        tracks.addAll(result);

                        System.out.println(
                                "  取得曲数: " + result.size()
                        );
                    }

                } catch (Exception e) {

                    failures.add(
                            release.title() + " : " + e.getMessage()
                    );

                    System.out.println(
                            "  取得失敗: " + e.getMessage()
                    );
                }

                // サーバーへの負荷を抑える
                Thread.sleep(1500);
            }

            // 3. 全曲一覧CSV
            exportTracks(tracks);

            // 4. 重複候補を抽出
            detectDuplicates(tracks);

            // 5. 取得失敗一覧
            exportFailures(failures);

            // 6. アーティスト名不明の曲数
            long unknownArtistCount = tracks.stream()
                    .filter(t -> isUnknownArtist(t.artist()))
                    .count();

            // 7. 最終結果
            System.out.println();
            System.out.println("================================");
            System.out.println("調査結果");
            System.out.println("================================");

            System.out.println(
                    "作品数: " + releases.size()
            );

            System.out.println(
                    "取得トラック数: " + tracks.size()
            );

            System.out.println(
                    "アーティスト名不明の曲数: " +
                            unknownArtistCount
            );

            System.out.println(
                    "取得失敗作品数: " + failures.size()
            );

            System.out.println("調査終了");

        } catch (Exception e) {

            System.out.println("処理を中断しました");
            e.printStackTrace();
        }
    }

    // ========================================
    // 作品一覧取得
    // ========================================

    private static List<Release> collectReleases()
            throws IOException {

        String url = API_URL + "band_details";

        String json = Jsoup.connect(url)
                .data("band_id", BAND_ID)
                .ignoreContentType(true)
                .userAgent("Mozilla/5.0")
                .timeout(30000)
                .execute()
                .body();

        JsonNode root = MAPPER.readTree(json);

        JsonNode discography = root.path("discography");

        if (!discography.isArray()) {
            throw new IOException(
                    "discographyを取得できません"
            );
        }

        List<Release> releases = new ArrayList<>();

        for (JsonNode item : discography) {

            String id =
                    item.path("item_id").asText("");

            String type =
                    item.path("item_type").asText("");

            String title =
                    item.path("title").asText("");

            String date =
                    item.path("release_date").asText("");

            if (id.isBlank() || title.isBlank()) {
                continue;
            }

            releases.add(
                    new Release(id, type, title, date)
            );
        }

        return releases;
    }

    // ========================================
    // トラック情報取得
    // ========================================

    private static List<Track> collectTracks(
            Release release) throws IOException {

        String type;

        if (release.type().equalsIgnoreCase("album")
                || release.type().equalsIgnoreCase("a")) {

            type = "a";

        } else if (release.type().equalsIgnoreCase("track")
                || release.type().equalsIgnoreCase("t")) {

            type = "t";

        } else {

            throw new IOException(
                    "未対応の作品タイプ: " + release.type()
            );
        }

        String url = API_URL + "tralbum_details";

        String json = Jsoup.connect(url)
                .data("band_id", BAND_ID)
                .data("tralbum_id", release.id())
                .data("tralbum_type", type)
                .ignoreContentType(true)
                .userAgent("Mozilla/5.0")
                .timeout(30000)
                .execute()
                .body();

        JsonNode root = MAPPER.readTree(json);

        JsonNode trackList = root.path("tracks");

        if (!trackList.isArray()) {
            throw new IOException(
                    "tracks配列が見つかりません"
            );
        }

        String album = root.path("title")
                .asText(release.title());

        String defaultArtist = readArtist(root);

        if (isLabelName(defaultArtist)) {
            defaultArtist = "";
        }

        List<Track> result = new ArrayList<>();

        for (JsonNode item : trackList) {

            String rawTitle =
                    item.path("title").asText("");

            if (rawTitle.isBlank()) {
                continue;
            }

            String rawArtist = readArtist(item);

            TrackInfo info = normalizeTrackInfo(
                    rawArtist,
                    rawTitle,
                    defaultArtist
            );

            String artist = info.artist();
            String title = info.title();

            double duration =
                    item.path("duration").asDouble(0);

            String trackId =
                    item.path("track_id").asText("");

            String trackUrl =
                    item.path("track_url").asText("");

            if (trackUrl.isBlank()) {

                trackUrl = trackId.isBlank()
                        ? BASE_URL + "/album/" + release.id()
                        : BASE_URL + "/track/" + trackId;
            }

            result.add(
                    new Track(
                            album,
                            artist,
                            title,
                            duration,
                            trackUrl
                    )
            );
        }

        return result;
    }

    // ========================================
    // アーティスト情報の取得
    // ========================================

    private static String readArtist(JsonNode node) {

        String artist = readArtistField(
                node, "band_name"
        );

        if (!artist.isBlank()) {
            return artist;
        }

        artist = readArtistField(
                node, "tralbum_artist"
        );

        if (!artist.isBlank()) {
            return artist;
        }

        artist = readArtistField(
                node, "artist"
        );

        if (!artist.isBlank()) {
            return artist;
        }

        return readArtistField(
                node, "artist_name"
        );
    }

    private static String readArtistField(
            JsonNode node,
            String field) {

        JsonNode value = node.path(field);

        if (value.isTextual()) {
            return value.asText().trim();
        }

        if (value.isObject()) {

            String name = value.path("name")
                    .asText("");

            if (!name.isBlank()) {
                return name.trim();
            }

            name = value.path("artist_name")
                    .asText("");

            if (!name.isBlank()) {
                return name.trim();
            }
        }

        return "";
    }

    private static boolean isLabelName(String artist) {

        return artist != null
                && artist.trim().equalsIgnoreCase(LABEL_NAME);
    }

    private static boolean isUnknownArtist(String artist) {

        return artist == null
                || artist.isBlank()
                || artist.equalsIgnoreCase("Unknown Artist");
    }

    // ========================================
    // アーティスト名・曲名の整理
    // ========================================

    private static TrackInfo normalizeTrackInfo(
            String rawArtist,
            String rawTitle,
            String defaultArtist) {

        String artist = rawArtist == null
                ? ""
                : rawArtist.trim();

        String title = rawTitle == null
                ? ""
                : rawTitle.trim();

        // レーベル名や不明なアーティストの場合、
        // 曲名から「アーティスト - 曲名」を分離
        if (isUnknownArtist(artist) || isLabelName(artist)) {

            int separator = title.indexOf(" - ");

            if (separator > 0
                    && separator + 3 < title.length()) {

                String extractedArtist =
                        title.substring(0, separator).trim();

                String extractedTitle =
                        title.substring(separator + 3).trim();

                if (!extractedArtist.isBlank()
                        && !extractedTitle.isBlank()) {

                    artist = extractedArtist;
                    title = extractedTitle;
                }
            }
        }

        // 作品全体のアーティスト名を補完
        if (isUnknownArtist(artist) || isLabelName(artist)) {

            if (defaultArtist != null
                    && !isUnknownArtist(defaultArtist)
                    && !isLabelName(defaultArtist)) {

                artist = defaultArtist.trim();
            }
        }

        if (isUnknownArtist(artist) || isLabelName(artist)) {
            artist = "Unknown Artist";
        }

        return new TrackInfo(artist, title);
    }

    // ========================================
    // 重複候補検出
    // ========================================

    private static void detectDuplicates(
            List<Track> tracks) throws IOException {

        // アーティスト名ごとにトラックを分類
        Map<String, List<Integer>> artistGroups =
                new LinkedHashMap<>();

        for (int i = 0; i < tracks.size(); i++) {

            Track track = tracks.get(i);

            if (isUnknownArtist(track.artist())) {
                continue;
            }

            String artistKey =
                    normalizeForMatch(track.artist());

            if (artistKey.isBlank()) {
                continue;
            }

            artistGroups.computeIfAbsent(
                    artistKey,
                    k -> new ArrayList<>()
            ).add(i);
        }

        // Union-Findによる候補グループ管理
        int[] parent = new int[tracks.size()];

        for (int i = 0; i < parent.length; i++) {
            parent[i] = i;
        }

        // 同じアーティストの曲同士を比較
        for (List<Integer> indices : artistGroups.values()) {

            for (int i = 0; i < indices.size(); i++) {

                int firstIndex = indices.get(i);

                Track first = tracks.get(firstIndex);

                String firstTitle =
                        normalizeForMatch(first.title());

                if (firstTitle.isBlank()) {
                    continue;
                }

                for (int j = i + 1; j < indices.size(); j++) {

                    int secondIndex = indices.get(j);

                    Track second = tracks.get(secondIndex);

                    String secondTitle =
                            normalizeForMatch(second.title());

                    if (secondTitle.isBlank()) {
                        continue;
                    }

                    // 曲名の一致・類似度を判定
                    if (isTitleMatch(
                            first.title(),
                            second.title(),
                            firstTitle,
                            secondTitle
                    )) {

                        union(parent, firstIndex, secondIndex);
                    }
                }
            }
        }

        // Union-Findの結果をグループ化
        Map<Integer, List<Track>> duplicateGroups =
                new LinkedHashMap<>();

        for (int i = 0; i < tracks.size(); i++) {

            int root = find(parent, i);

            duplicateGroups.computeIfAbsent(
                    root,
                    k -> new ArrayList<>()
            ).add(tracks.get(i));
        }

        // CSV出力
        List<String> lines = new ArrayList<>();

        lines.add(
                "Group,Artist,Track,Album,Duration,URL," +
                        "Title Match,Duration Difference,Classification"
        );

        int groupCount = 0;
        int candidateTrackCount = 0;

        for (List<Track> group : duplicateGroups.values()) {

            if (group.size() < 2) {
                continue;
            }

            groupCount++;
            candidateTrackCount += group.size();

            // グループ内の再生時間の差を計算
            double minDuration = group.stream()
                    .mapToDouble(Track::duration)
                    .min()
                    .orElse(0);

            double maxDuration = group.stream()
                    .mapToDouble(Track::duration)
                    .max()
                    .orElse(0);

            double difference =
                    maxDuration - minDuration;

            // 曲名の一致方法を判定
            Set<String> normalizedTitles = new HashSet<>();

            for (Track track : group) {
                normalizedTitles.add(
                        normalizeForMatch(track.title())
                );
            }

            String titleMatch =
                    normalizedTitles.size() == 1
                            ? "Normalized exact match"
                            : "Similar title";

            // 再生時間による分類
            String classification;

            if (difference <= HIGH_PROBABILITY_SECONDS) {

                classification = "High probability candidate";

            } else if (difference <= CHECK_REQUIRED_SECONDS) {

                classification = "Possible duplicate - check required";

            } else {

                classification = "Different version candidate";
            }

            // CSVに出力
            for (Track track : group) {

                lines.add(
                        groupCount + "," +
                                csv(track.artist()) + "," +
                                csv(track.title()) + "," +
                                csv(track.album()) + "," +
                                track.duration() + "," +
                                csv(track.url()) + "," +
                                csv(titleMatch) + "," +
                                String.format(
                                        Locale.ROOT,
                                        "%.3f",
                                        difference
                                ) + "," +
                                csv(classification)
                );
            }
        }

        writeCsv("dreamhop_duplicates.csv", lines);

        System.out.println();
        System.out.println("================================");
        System.out.println("重複候補の調査結果");
        System.out.println("================================");

        System.out.println(
                "重複候補グループ数: " + groupCount
        );

        System.out.println(
                "候補に含まれるトラック数: " +
                        candidateTrackCount
        );
    }

    // ========================================
    // 曲名の一致・類似度判定
    // ========================================

    private static boolean isTitleMatch(
            String originalFirst,
            String originalSecond,
            String normalizedFirst,
            String normalizedSecond) {

        // 正規化後の完全一致
        if (normalizedFirst.equals(normalizedSecond)) {
            return true;
        }

        // 短い曲名は誤判定を避けるため類似度判定しない
        if (normalizedFirst.length() < MIN_TITLE_LENGTH
                || normalizedSecond.length() < MIN_TITLE_LENGTH) {
            return false;
        }

        // Remixなどのバージョン表記が異なる場合は除外
        if (!getVersionMarkers(originalFirst)
                .equals(getVersionMarkers(originalSecond))) {
            return false;
        }

        double similarity = calculateSimilarity(
                normalizedFirst,
                normalizedSecond
        );

        return similarity >= SIMILARITY_THRESHOLD;
    }

    // ========================================
    // 曲名の正規化
    // ========================================

    private static String normalizeForMatch(String value) {

        if (value == null) {
            return "";
        }

        // UnicodeをNFKC形式に統一
        String normalized = Normalizer.normalize(
                value,
                Normalizer.Form.NFKC
        );

        // 小文字化
        normalized = normalized.toLowerCase(Locale.ROOT);

        // 空白・記号などを取り除き、文字と数字だけ残す
        StringBuilder result = new StringBuilder();

        normalized.codePoints().forEach(codePoint -> {

            if (Character.isLetterOrDigit(codePoint)) {
                result.appendCodePoint(codePoint);
            }
        });

        return result.toString();
    }

    // ========================================
    // バージョン表記の抽出
    // ========================================

    private static Set<String> getVersionMarkers(String title) {

        String normalized = Normalizer.normalize(
                title,
                Normalizer.Form.NFKC
        ).toLowerCase(Locale.ROOT);

        // 記号を空白に置き換えて単語単位で判定
        normalized = normalized.replaceAll(
                "[^\\p{L}\\p{N}]+",
                " "
        );

        Set<String> markers = new HashSet<>();

        Set<String> versionWords = Set.of(
                "remix",
                "remastered",
                "remaster",
                "instrumental",
                "extended",
                "radio",
                "edit",
                "acoustic",
                "live",
                "demo",
                "version",
                "mix",
                "sped",
                "slowed",
                "nightcore",
                "cover",
                "alternate",
                "alt",
                "original"
        );

        for (String word : normalized.split("\\s+")) {

            if (versionWords.contains(word)) {
                markers.add(word);
            }
        }

        return markers;
    }

    // ========================================
    // 文字列の類似度計算
    // ========================================

    private static double calculateSimilarity(
            String first,
            String second) {

        int maxLength = Math.max(
                first.length(),
                second.length()
        );

        if (maxLength == 0) {
            return 1.0;
        }

        int distance = levenshteinDistance(
                first,
                second
        );

        return 1.0 - (double) distance / maxLength;
    }

    // 編集距離（Levenshtein Distance）
    private static int levenshteinDistance(
            String first,
            String second) {

        int lengthFirst = first.length();
        int lengthSecond = second.length();

        int[] previous = new int[lengthSecond + 1];
        int[] current = new int[lengthSecond + 1];

        for (int j = 0; j <= lengthSecond; j++) {
            previous[j] = j;
        }

        for (int i = 1; i <= lengthFirst; i++) {

            current[0] = i;

            for (int j = 1; j <= lengthSecond; j++) {

                int cost = first.charAt(i - 1)
                        == second.charAt(j - 1)
                        ? 0
                        : 1;

                current[j] = Math.min(
                        Math.min(
                                current[j - 1] + 1,
                                previous[j] + 1
                        ),
                        previous[j - 1] + cost
                );
            }

            int[] temp = previous;
            previous = current;
            current = temp;
        }

        return previous[lengthSecond];
    }

    // ========================================
    // Union-Find
    // ========================================

    private static int find(int[] parent, int x) {

        if (parent[x] != x) {
            parent[x] = find(parent, parent[x]);
        }

        return parent[x];
    }

    private static void union(
            int[] parent,
            int first,
            int second) {

        int rootFirst = find(parent, first);
        int rootSecond = find(parent, second);

        if (rootFirst != rootSecond) {
            parent[rootSecond] = rootFirst;
        }
    }

    // ========================================
    // CSV出力
    // ========================================

    private static void exportReleases(
            List<Release> releases) throws IOException {

        List<String> lines = new ArrayList<>();

        lines.add(
                "Item ID,Type,Title,Release Date"
        );

        for (Release r : releases) {

            lines.add(
                    csv(r.id()) + "," +
                            csv(r.type()) + "," +
                            csv(r.title()) + "," +
                            csv(r.releaseDate())
            );
        }

        writeCsv("dreamhop_releases.csv", lines);
    }

    private static void exportTracks(
            List<Track> tracks) throws IOException {

        List<String> lines = new ArrayList<>();

        lines.add(
                "Album,Artist,Track,Duration,URL"
        );

        for (Track t : tracks) {

            lines.add(
                    csv(t.album()) + "," +
                            csv(t.artist()) + "," +
                            csv(t.title()) + "," +
                            t.duration() + "," +
                            csv(t.url())
            );
        }

        writeCsv("dreamhop_tracks.csv", lines);
    }

    private static void exportFailures(
            List<String> failures) throws IOException {

        List<String> lines = new ArrayList<>();

        lines.add("Failure");

        for (String failure : failures) {
            lines.add(csv(failure));
        }

        writeCsv("dreamhop_failures.csv", lines);
    }

    private static void writeCsv(
            String filename,
            List<String> lines) throws IOException {

        Files.write(
                Path.of(filename),
                lines,
                StandardCharsets.UTF_8
        );

        System.out.println(
                "CSV出力: " + filename
        );
    }

    private static String csv(String value) {

        if (value == null) {
            value = "";
        }

        return "\"" +
                value.replace("\"", "\"\"") +
                "\"";
    }
}