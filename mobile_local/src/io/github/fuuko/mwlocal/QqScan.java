package io.github.fuuko.mwlocal;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Read-only inventory. The caller supplies the OS storage root, never a model-supplied path. */
final class QqScan {
    private static final String APP = "Android/data/com.tencent.mobileqq";
    private static final String[] ROOTS = {
        "Download/QQ", "Pictures/QQ", "Movies/QQ", "Tencent/QQfile_recv", "Tencent/MobileQQ",
        "Android/media/com.tencent.mobileqq", APP
    };
    private static final int ENTRIES = 100000, DEPTH = 18, MAX_REVIEW = 3000;
    private static final long MIB = 1024L * 1024, MAX_FILE = 128 * MIB, READ_LIMIT = 3072 * MIB;
    private static final long AGE_MS = 24L * 60 * 60 * 1000;
    private static final Pattern SENSITIVE = Pattern.compile(
        "(^|/)(databases?|db|shared_prefs|messages?|msg|logs?|keys?|accounts?|backups?|chathistory|history)(/|$)"
        + "|\\.(?:db[0-9]*|sqlite[0-9]*|realm)(?:[.-].*)?$|\\.(?:bak|key|pem|xml|log|json|ini|conf|cfg|nomedia)$");
    // An exact allowlist of cache parents. No substring matching or recursive descent under arbitrary parents.
    private static final Pattern CACHE_PARENT = Pattern.compile(
        "(?:android/data/com\\.tencent\\.mobileqq/cache(?:/(?:image|images|pic|thumb|thumbnail|diskcache))?"
        + "|(?:(?:android/(?:data|media)/com\\.tencent\\.mobileqq/)?tencent/mobileqq/(?:[0-9]{5,12}/)?"
        + "(?:cache|diskcache|piccache|imagecache|thumb|thumbnail|thumbnails)))"
        + "(?:/[a-f0-9]{1,2}){0,3}");
    private static final Pattern TEMP = Pattern.compile("[a-z0-9_-]{1,96}\\.(tmp|cache|thumb|thumbnail)");
    // A matching name is never sufficient to remove these. They must also have an independently
    // verified full-content duplicate, with one retained file outside every proposed operation.
    private static final Pattern CACHE_IMAGE = Pattern.compile("[a-z0-9_@{}-]{1,180}(?:\\.(?:0|jpg|jpeg|png|gif|webp|bmp))?");
    private static final Pattern UNSAFE = Pattern.compile("[\\\\:\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");

    final class Entry {
        final Path path;
        final String relative;
        final long size, modified;
        final Object key;
        final boolean cache, temporary, eligible;
        String type;
        byte[] digest;
        Entry keeper;

        Entry(Path path, BasicFileAttributes a, Object identity) {
            this.path = path;
            relative = base.relativize(path).toString().replace(java.io.File.separatorChar, '/');
            size = a.size();
            modified = a.lastModifiedTime().toMillis();
            key = identity;
            String lower = relative.toLowerCase(Locale.ROOT);
            int slash = lower.lastIndexOf('/');
            String name = lower.substring(slash + 1);
            cache = slash > 0 && CACHE_PARENT.matcher(lower.substring(0, slash)).matches();
            temporary = cache && TEMP.matcher(name).matches();
            eligible = cache && (temporary || CACHE_IMAGE.matcher(name).matches())
                && modified > 0 && System.currentTimeMillis() - modified >= AGE_MS && key != null
                && size > 0 && size <= MAX_FILE && Files.isWritable(path);
        }

        private boolean matches(Path file) throws IOException {
            BasicFileAttributes a = attrs(file);
            return a.isRegularFile() && a.size() == size && a.lastModifiedTime().toMillis() == modified
                && key != null && key.equals(keyOf.apply(file, a));
        }

        boolean unchanged(Path base, BooleanSupplier cancelled) throws IOException {
            return digest != null && Arrays.equals(digest, hash(base, path, cancelled));
        }

        byte[] hash(Path base, Path file, BooleanSupplier cancelled) throws IOException {
            if (!safeDirectory(base, file.getParent()) || !matches(file)) throw new Changed();
            MessageDigest md;
            try { md = MessageDigest.getInstance("SHA-256"); }
            catch (NoSuchAlgorithmException unavailable) { throw new AssertionError(unavailable); }
            long read = 0;
            byte[] buffer = new byte[32768];
            try (InputStream in = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                for (int n; (n = in.read(buffer)) != -1; ) {
                    check(cancelled);
                    if ((read += n) > size) throw new Changed();
                    md.update(buffer, 0, n);
                }
            }
            if (read != size || !matches(file)) throw new Changed();
            return md.digest();
        }
    }

    private static final class Count {
        long bytes;
        int files;
        void add(Entry f) { files++; bytes += f.size; }
        JSONObject json() throws JSONException { return new JSONObject().put("files", files).put("bytes", bytes); }
    }

    private final JSONArray roots = new JSONArray();
    private final Map<String, Count> groups = new LinkedHashMap<>();
    private final Map<String, Count> cacheGroups = new LinkedHashMap<>();
    private final Map<String, Integer> omissions = new TreeMap<>();
    private final Count total = new Count(), extra = new Count(), safe = new Count();
    private int seen, unreadable, hashed, skippedHash, skippedLinks, protectedFiles, duplicates, overflow, visible;
    private boolean limited;
    private long hashBytes;
    final Path base;
    final List<Entry> candidates = new ArrayList<>();
    // Local review only, never included in the tool receipt. Keep the largest groups for display.
    static final class Duplicate {
        final long bytes;
        final int copies;
        final String sample;
        final byte[] digest;
        Duplicate(List<Entry> files) {
            copies = files.size();
            digest = files.get(0).digest;
            bytes = files.get(0).size * (copies - 1);
            StringBuilder names = new StringBuilder();
            for (int i = 0; i < Math.min(3, copies); i++) names.append('\n').append(files.get(i).relative);
            if (copies > 3) names.append("\n…");
            sample = names.toString();
        }
    }
    final List<Duplicate> examples = new ArrayList<>();
    final String id = UUID.randomUUID().toString();

    private final BiFunction<Path, BasicFileAttributes, Object> keyOf;
    private static final class Changed extends IOException {}
    private static void tick(Map<String, Integer> counts, String key) {
        counts.put(key, counts.getOrDefault(key, 0) + 1);
    }
    private static String reason(Exception error) {
        String detail = error instanceof FileSystemException ? ((FileSystemException)error).getReason() : null;
        if (detail != null) {
            for (String reason : new String[]{"Permission denied", "Operation not permitted", "Too many open files",
                    "Input/output error", "No such file or directory", "Invalid argument", "File name too long"})
                if (detail.contains(reason)) return reason;
        }
        return error.getClass().getSimpleName();
    }
    private QqScan(Path base, BiFunction<Path, BasicFileAttributes, Object> keyOf) {
        this.base = base;
        this.keyOf = keyOf;
    }

    private static BasicFileAttributes attrs(Path file) throws IOException {
        return Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }
    static boolean safeDirectory(Path base, Path dir) throws IOException {
        if (!dir.isAbsolute() || !dir.startsWith(base) || !dir.normalize().equals(dir)
                || !attrs(base).isDirectory()) return false;
        Path current = base;
        for (Path part : base.relativize(dir)) {
            current = current.resolve(part);
            if (!attrs(current).isDirectory()) return false;
        }
        return true;
    }
    private static void check(BooleanSupplier stop) throws InterruptedIOException {
        if (stop.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已停止 QQ 扫描");
    }
    private static String category(Entry file, String lower, boolean sensitive) {
        if (sensitive) return "记录与配置（仅统计）";
        if (file.cache || lower.startsWith("android/data/com.tencent.mobileqq/cache/")
                || lower.contains("/diskcache/") || lower.contains("/thumb/")) return "缓存与缩略图";
        if (lower.contains("/chatpic/") || lower.contains("/emoji/") || lower.contains("/hotpic/"))
            return "聊天图片与表情";
        if (lower.startsWith("pictures/") || lower.startsWith("movies/") || lower.contains("/photo/")
                || lower.contains("/qq_images/")) return "图片与视频";
        if (lower.startsWith("download/") || lower.contains("/qqfile_recv/")) return "下载与接收";
        if (lower.contains("/cachetencentdocs/")) return "腾讯文档（保护）";
        if (lower.contains("/files/")) return "应用文件（保护）";
        return "其他";
    }
    static String cacheType(Entry f) {
        String lower = "/" + f.relative.toLowerCase(Locale.ROOT);
        if (lower.contains("/diskcache/")) return "磁盘缓存";
        if (lower.contains("/thumb/") || lower.contains("/thumbnail/") || lower.contains("/thumbnails/"))
            return "缩略图";
        if (lower.contains("/imagecache/") || lower.contains("/piccache/")) return "图片缓存";
        if (lower.contains("/com.tencent.mobileqq/cache/")) return "应用缓存";
        return "其他缓存";
    }
    JSONObject cacheBreakdown() throws JSONException {
        JSONObject result = new JSONObject();
        for (Map.Entry<String, Count> item : cacheGroups.entrySet()) result.put(item.getKey(), item.getValue().json());
        return result;
    }

    static QqScan scan(Path external, BooleanSupplier cancelled) throws IOException, JSONException {
        return scan(external, cancelled, (p, a) -> a.fileKey());
    }
    static QqScan scan(Path external, BooleanSupplier cancelled,
            BiFunction<Path, BasicFileAttributes, Object> keyOf) throws IOException, JSONException {
        QqScan scan = new QqScan(external.toRealPath(), keyOf);
        scan.collect(cancelled);
        return scan;
    }
    private void collect(BooleanSupplier cancelled) throws IOException, JSONException {
        final long start = System.nanoTime();
        Set<Object> identities = new HashSet<>();
        Map<Long, List<Entry>> bySize = new TreeMap<>();
        for (String relative : ROOTS) {
            check(cancelled);
            Path root = base.resolve(relative);
            Count count = new Count();
            int before = unreadable;
            String state;
            if (limited) state = "limit";
            else try {
                if (!safeDirectory(base, root)) throw new IOException();
                Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), DEPTH, new SimpleFileVisitor<Path>() {
                    private boolean limit() throws InterruptedIOException {
                        check(cancelled);
                        return limited = ++seen > ENTRIES || System.nanoTime() - start > 45000000000L;
                    }
                    @Override public FileVisitResult preVisitDirectory(Path p, BasicFileAttributes a) throws IOException {
                        if (p.getFileName().toString().startsWith("MW待清理-")) return FileVisitResult.SKIP_SUBTREE;
                        return limit() ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFile(Path p, BasicFileAttributes a) throws IOException {
                        if (limit()) return FileVisitResult.TERMINATE;
                        Object key = keyOf.apply(p, a);
                        if (a.isDirectory()) { unreadable++; tick(omissions, "scan.depth"); }
                        else if (!a.isRegularFile() || (key != null && !identities.add(key))) skippedLinks++;
                        else {
                            Entry f = new Entry(p, a, key);
                            total.add(f);
                            count.add(f);
                            String lower = f.relative.toLowerCase(Locale.ROOT);
                            boolean sensitive = SENSITIVE.matcher(lower).find() || UNSAFE.matcher(f.relative).find();
                            f.type = category(f, lower, sensitive);
                            if (f.type.equals("缓存与缩略图"))
                                cacheGroups.computeIfAbsent(cacheType(f), k -> new Count()).add(f);
                            groups.computeIfAbsent(f.type, k -> new Count()).add(f);
                            if (sensitive) protectedFiles++;
                            else if (f.size > 0) bySize.computeIfAbsent(f.size, k -> new ArrayList<>()).add(f);
                        }
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFileFailed(Path p, IOException e) throws IOException {
                        if (p.equals(root)) throw e;
                        tick(omissions, "scan." + reason(e));
                        unreadable++;
                        return limit() ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult postVisitDirectory(Path p, IOException e) throws IOException {
                        if (e != null) { unreadable++; tick(omissions, "list." + reason(e)); }
                        check(cancelled);
                        return FileVisitResult.CONTINUE;
                    }
                });
                visible++;
                state = limited || unreadable != before ? "partial" : "visible";
            } catch (NoSuchFileException e) { state = "missing_or_hidden"; }
            catch (InterruptedIOException stop) { throw stop; }
            catch (IOException | SecurityException denied) { state = "blocked"; }
            roots.put(count.json().put("root", relative).put("state", state));
        }
        // Only read matching sizes and potential temporary files. Never use a partial hash as proof.
        for (List<Entry> sameSize : bySize.values()) {
            Map<String, List<Entry>> byDigest = new HashMap<>();
            for (Entry f : sameSize) {
                check(cancelled);
                if (sameSize.size() == 1 && !(f.eligible && f.temporary)) continue;
                if (f.size > MAX_FILE || f.size + hashBytes > READ_LIMIT || System.nanoTime() - start > 90000000000L) {
                    tick(omissions, f.size > MAX_FILE ? "hash.large" :
                        f.size + hashBytes > READ_LIMIT ? "hash.byteLimit" : "hash.timeLimit");
                    skippedHash++;
                    continue;
                }
                hashBytes += f.size;
                try {
                    f.digest = f.hash(base, f.path, cancelled);
                    hashed++;
                    String key = Base64.getEncoder().encodeToString(f.digest);
                    byDigest.computeIfAbsent(key, k -> new ArrayList<>()).add(f);
                } catch (InterruptedIOException stop) { throw stop; }
                catch (IOException | SecurityException error) { skippedHash++; tick(omissions, "hash." + reason(error)); }
            }
            for (List<Entry> matches : byDigest.values()) {
                Entry keep = null;
                if (matches.size() > 1) {
                    duplicates++;
                    examples.add(new Duplicate(matches));
                    if (examples.size() > 120)
                        examples.remove(Collections.min(examples, Comparator.comparingLong(d -> d.bytes)));
                    // Prefer an original. Even groups made entirely of cache files keep one copy.
                    for (Entry f : matches) if (keep == null || (!f.eligible && keep.eligible)
                            || (!f.cache && keep.cache)) keep = f;
                }
                for (Entry f : matches) {
                    if (f == keep) continue;
                    if (keep != null) extra.add(f);
                    if (!f.eligible || (keep == null && !f.temporary)) continue;
                    f.keeper = keep;
                    candidates.add(f);
                }
            }
        }
        candidates.sort((a, b) -> Long.compare(b.size, a.size));
        examples.sort((a, b) -> Long.compare(b.bytes, a.bytes));
        if (candidates.size() > MAX_REVIEW) {
            overflow = candidates.size() - MAX_REVIEW;
            candidates.subList(MAX_REVIEW, candidates.size()).clear();
        }
        for (Entry f : candidates) safe.add(f);
        check(cancelled);
    }

    JSONObject summary() throws JSONException {
        JSONObject categories = new JSONObject();
        for (Map.Entry<String, Count> item : groups.entrySet()) categories.put(item.getKey(), item.getValue().json());
        return new JSONObject().put("ok", true).put("readOnly", true).put("scanId", id)
            .put("review", safe.json()).put("reviewOverflow", overflow)
            .put("visibleRoots", visible).put("total", total.json()).put("byType", categories)
            .put("duplicateGroups", duplicates).put("duplicateExtraCopies", extra.json())
            .put("sha256Files", hashed).put("hashSkipped", skippedHash).put("metadataOnly", protectedFiles)
            .put("omissions", new JSONObject(omissions)).put("cacheBreakdown", cacheBreakdown())
            .put("truncated", limited).put("unreadable", unreadable).put("linksSkipped", skippedLinks)
            .put("roots", roots).put("notice", "仅限主存储可见 QQ 目录。未找到也可能是系统隐藏。"
                + "重复按完整 SHA-256，只是统计，不能等同可清理量。清单只收录超过一天的明确临时缓存和有保留副本的缓存，"
                + "原图、聊天、收件及其他资料不列入。尚未清理。");
    }
}
