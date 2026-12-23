package io.github.fuuko.mwlocal;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.text.format.Formatter;
import android.widget.Button;
import android.widget.Toast;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Native-only, one directory per invocation. Never persist grants or send file names to the page. */
final class PhoneCleanup {
    private static final int REQUEST = 4619, MAX_ROWS = 2000, MAX_BATCH = 50;
    private static final String LOCAL = "com.android.externalstorage.documents";
    private static final Pattern UNSAFE = Pattern.compile("[/:\\\\\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");
    private static final String[] COLUMNS = {
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS
    };
    private static final int MOVE = Document.FLAG_SUPPORTS_MOVE, DELETE = Document.FLAG_SUPPORTS_DELETE;
    private final Activity activity;
    private final ContentResolver resolver;
    private boolean picking, closed;
    private AlertDialog dialog;
    private CancellationSignal job;

    PhoneCleanup(Activity activity) {
        this.activity = activity;
        resolver = activity.getContentResolver();
    }

    void open() {
        if (closed || picking || job != null || (dialog != null && dialog.isShowing()))
            throw new IllegalStateException("请等上一次文件清理结束后重试");
        AlertDialog.Builder entry = new AlertDialog.Builder(activity).setTitle("文件清理")
            .setMessage("选择手机或存储卡中的一个文件夹。只检查这一层的前 " + MAX_ROWS + " 项，按大小列出可处理的文件。"
                + "勾选后可移到待清理目录或永久删除。\n\n清单只在本机显示，系统选择器授予的目录权限不会保存。")
            .setNegativeButton("取消", null)
            .setPositiveButton("选择文件夹", (d, w) -> {
                if (closed || dialog != d || picking) return;
                picking = true;
                try {
                    activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                        .putExtra(Intent.EXTRA_LOCAL_ONLY, true), REQUEST);
                } catch (RuntimeException unavailable) {
                    picking = false;
                    note("无法打开系统文件选择器。");
                }
            });
        if (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager())
            entry.setNeutralButton("下载目录", (d, w) -> scan(new Downloads()));
        show(entry);
    }

    boolean onActivityResult(int code, int result, Intent data) {
        if (code != REQUEST) return false;
        if (closed || !picking) return true;
        picking = false;
        if (result != Activity.RESULT_OK || data == null) return true;
        Uri tree = data.getData();
        if (tree == null || !"content".equals(tree.getScheme()) || !LOCAL.equals(tree.getAuthority())
                || !DocumentsContract.isTreeUri(tree) || tree.getPathSegments().size() != 2
                || !validFolder(DocumentsContract.getTreeDocumentId(tree))) {
            note("请选择手机或存储卡上的本地子目录。");
            return true;
        }
        if ((data.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == 0) {
            note("此目录没有写入权限。");
            return true;
        }
        scan(new Folder(tree));
        return true;
    }

    private void scan(Location folder) {
        run("正在读取文件清单…", false, folder::scan, files -> {
            if (files.isEmpty()) note("这层没有可安全处理的文件。子目录、只读文件和信息不完整的文件已略过。");
            else choose(folder, files, new boolean[files.size()]);
        });
    }

    void destroy() {
        closed = true;
        if (job != null) job.cancel();
        if (dialog != null) dialog.dismiss();
    }

    private AlertDialog show(AlertDialog.Builder builder) {
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
        dialog = builder.show();
        dialog.getWindow().getDecorView().setFilterTouchesWhenObscured(true);
        return dialog;
    }

    private void note(String text) {
        show(new AlertDialog.Builder(activity).setTitle("文件清理").setMessage(text)
            .setPositiveButton("知道了", null));
    }

    private interface Work<T> { T perform(CancellationSignal signal) throws Exception; }
    private <T> void run(String message, boolean reportPartial, Work<T> work, Consumer<T> done) {
        if (closed || job != null) return;
        CancellationSignal signal = new CancellationSignal();
        job = signal;
        AlertDialog progress = show(new AlertDialog.Builder(activity).setMessage(message)
            .setOnCancelListener(d -> signal.cancel())
            .setNegativeButton("停止", (d, w) -> signal.cancel()));
        progress.setCanceledOnTouchOutside(false);
        new Thread(() -> {
            Runnable result;
            try {
                T value = work.perform(signal);
                result = () -> {
                    if (!signal.isCanceled() || reportPartial) done.accept(value);
                };
            } catch (Exception e) {
                result = () -> {
                    if (!signal.isCanceled()) note("无法核对目录或文件，请选择仍可读写的本地目录后重试。");
                };
            }
            Runnable finish = result;
            activity.runOnUiThread(() -> {
                if (closed || job != signal || activity.isFinishing() || activity.isDestroyed()) return;
                job = null;
                progress.dismiss();
                finish.run();
            });
        }, "MW-file-cleanup").start();
    }

    // ExternalStorageProvider uses volume:relative/path. Do not extend this to opaque IDs or cloud providers.
    static boolean validFolder(String id) {
        if (id == null || id.indexOf(':') <= 0 || id.indexOf(':') != id.lastIndexOf(':')) return false;
        for (String part : id.replace(':', '/').split("/", -1)) if (!validName(part)) return false;
        return true;
    }

    private static boolean validName(String name) {
        return name != null && !name.isEmpty() && !name.equals(".") && !name.equals("..")
            && !UNSAFE.matcher(name).find();
    }

    static final class FileInfo {
        final String id, name, mime;
        final long bytes, modified;
        final int flags;

        FileInfo(String id, String name, String mime, long bytes, long modified, int flags) {
            this.id = id; this.name = name; this.mime = mime;
            this.bytes = bytes; this.modified = modified; this.flags = flags;
        }

        boolean eligible(String parent) {
            return validName(name) && (parent + "/" + name).equals(id) && bytes >= 0 && modified > 0
                && mime != null && !mime.isEmpty() && !Document.MIME_TYPE_DIR.equals(mime)
                && (flags & Document.FLAG_VIRTUAL_DOCUMENT) == 0 && (flags & (MOVE | DELETE)) != 0;
        }

        boolean matches(FileInfo current, int operation) {
            return current != null && (operation == DELETE || operation == MOVE)
                && (flags & current.flags & operation) != 0 && id.equals(current.id) && name.equals(current.name)
                && bytes == current.bytes && modified == current.modified && mime.equals(current.mime);
        }
    }

    private abstract class Location {
        final String id;
        Location(String id) { this.id = id; }
        abstract List<FileInfo> scan(CancellationSignal signal) throws IOException;
        abstract String apply(List<FileInfo> batch, String target, CancellationSignal signal);
    }

    // Android's folder picker cannot grant the Download root on Android 11+.
    // This alternate entry is explicit, local only, and has no caller-provided path.
    private final class Downloads extends Location {
        final Path root;
        Downloads() {
            super("primary:Download");
            root = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).toPath();
        }
        private boolean available() {
            return Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()
                && Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS);
        }
        FileInfo read(Path path) throws IOException {
            String name = path.getFileName().toString();
            if (!validName(name) || !root.equals(path.getParent())) return null;
            BasicFileAttributes attr = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attr.isRegularFile() || attr.fileKey()==null || !Files.isWritable(path)) return null;
            FileInfo f = new FileInfo(id+"/"+name, name, "file/"+attr.fileKey(), attr.size(),
                    attr.lastModifiedTime().toMillis(), MOVE|DELETE);
            return f.eligible(id) ? f : null;
        }
        List<FileInfo> scan(CancellationSignal signal) throws IOException {
            if (!available()) throw new IOException();
            List<FileInfo> files = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
                int count=0;
                for (Path path : stream) {
                    if (++count > MAX_ROWS) break;
                    signal.throwIfCanceled();
                    try {
                        FileInfo f=read(path);
                        if (f!=null) files.add(f);
                    } catch (IOException ignored) { /* unavailable item */ }
                }
            }
            files.sort((a,b)->Long.compare(b.bytes,a.bytes));
            return files;
        }
        String apply(List<FileInfo> batch, String target, CancellationSignal signal) {
            int success=0;
            long bytes=0;
            Path dest=null;
            StringBuilder skipped=new StringBuilder();
            for (FileInfo f : batch) {
                if (signal.isCanceled() || !available()) break;
                try {
                    Path file=root.resolve(f.name);
                    if (target!=null && dest==null && f.matches(read(file),MOVE))
                        dest=Files.createDirectory(root.resolve(target));
                    if (!f.matches(read(file),target==null ? DELETE : MOVE)) throw new IOException();
                    signal.throwIfCanceled();
                    if (target==null) Files.delete(file);
                    else if (dest!=null && Files.isDirectory(dest,LinkOption.NOFOLLOW_LINKS))
                        Files.move(file,dest.resolve(f.name));
                    else throw new IOException();
                    success++; bytes+=f.bytes;
                } catch (Exception e) { skipped.append("\n").append(f.name); }
            }
            return summary(signal, target, id, dest!=null, success, batch.size(), bytes, skipped);
        }
    }

    private final class Folder extends Location {
        final Uri tree, directory;

        Folder(Uri tree) {
            super(DocumentsContract.getTreeDocumentId(tree));
            this.tree = tree;
            directory = DocumentsContract.buildDocumentUriUsingTree(tree, id);
        }

        FileInfo read(Cursor c) {
            for (int i = 0; i < COLUMNS.length; i++) if (c.isNull(i)) return null;
            FileInfo file = new FileInfo(c.getString(0), c.getString(1), c.getString(2),
                c.getLong(3), c.getLong(4), c.getInt(5));
            return file.eligible(id) ? file : null;
        }

        List<FileInfo> scan(CancellationSignal signal) throws IOException {
            List<FileInfo> files = new ArrayList<>();
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id);
            try (Cursor c = resolver.query(children, COLUMNS, null, null, null, signal)) {
                if (c == null) throw new IOException();
                for (int i = 0; i < MAX_ROWS && c.moveToNext(); i++) {
                    signal.throwIfCanceled();
                    FileInfo file = read(c);
                    if (file != null) files.add(file);
                }
            }
            files.sort((a, b) -> Long.compare(b.bytes, a.bytes));
            signal.throwIfCanceled();
            return files;
        }

        boolean unchanged(Uri uri, FileInfo file, int operation, CancellationSignal signal) throws Exception {
            try (ParcelFileDescriptor fd = resolver.openFileDescriptor(uri, "r", signal)) {
                if (fd == null) return false;
                StructStat stat = Os.fstat(fd.getFileDescriptor());
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size != file.bytes) return false;
            }
            try (Cursor c = resolver.query(uri, COLUMNS, null, null, null, signal)) {
                return c != null && c.moveToFirst() && file.matches(read(c), operation) && !c.moveToNext();
            }
        }

        String apply(List<FileInfo> batch, String target, CancellationSignal signal) {
            int success = 0;
            long size = 0;
            Uri dest = null;
            boolean move = target != null;
            StringBuilder skipped = new StringBuilder();
            for (FileInfo file : batch) {
                if (signal.isCanceled()) break;
                try {
                    Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, file.id);
                    if (move && dest == null) {
                        if (!unchanged(uri, file, MOVE, signal)) {
                            skipped.append("\n").append(file.name);
                            continue;
                        }
                        signal.throwIfCanceled();
                        Uri made = DocumentsContract.createDocument(resolver, directory, Document.MIME_TYPE_DIR, target);
                        if (made == null || !LOCAL.equals(made.getAuthority())
                                || !(id + "/" + target).equals(DocumentsContract.getDocumentId(made))) break;
                        dest = made;
                    }
                    if (unchanged(uri, file, move ? MOVE : DELETE, signal)) {
                        signal.throwIfCanceled();
                        boolean ok = move ? DocumentsContract.moveDocument(resolver, uri, directory, dest) != null
                                          : DocumentsContract.deleteDocument(resolver, uri);
                        if (ok) { success++; size += file.bytes; continue; }
                    }
                } catch (Exception ignored) { /* No fallback, retry or alternative target. */ }
                skipped.append("\n").append(file.name);
            }
            return summary(signal, target, id, dest!=null, success, batch.size(), size, skipped);
        }
    }

    private String summary(CancellationSignal signal, String target, String id, boolean made,
                           int success, int total, long bytes, StringBuilder skipped) {
        return (signal.isCanceled() ? "已停止。\n" : "") + (target!=null ? "已移动 " : "已删除 ")
            + success + " / " + total + " 项，共 " + size(bytes)
            + (made ? "\n可用文件管理器从以下位置移回\n" + id + "/" + target : "")
            + (success < total ? "\n有文件未确认处理成功，请重新查看。"+skipped : "");
    }

    private String size(long bytes) { return Formatter.formatFileSize(activity, bytes); }

    private void choose(Location folder, List<FileInfo> files, boolean[] checked) {
        String[] labels = new String[files.size()];
        for (int i = 0; i < labels.length; i++) {
            FileInfo f = files.get(i);
            labels[i] = size(f.bytes) + "   " + f.name;
        }
        AlertDialog list = show(new AlertDialog.Builder(activity)
            .setTitle("按大小排列 · " + files.size() + " 项\n" + folder.id)
            .setMultiChoiceItems(labels, checked, (d, position, value) -> checked[position] = value)
            .setNegativeButton("取消", null).setNeutralButton("删除…", null).setPositiveButton("移走…", null));
        for (int op : new int[]{MOVE, DELETE}) {
            Button button = list.getButton(op == MOVE ? AlertDialog.BUTTON_POSITIVE : AlertDialog.BUTTON_NEUTRAL);
            button.setOnClickListener(v -> {
                if (closed || dialog != list || !list.isShowing()) return;
                List<FileInfo> batch = new ArrayList<>();
                for (int i = 0; i < checked.length; i++) if (checked[i]) batch.add(files.get(i));
                String hint = null;
                if (batch.isEmpty()) hint = "请先勾选文件";
                else if (batch.size() > MAX_BATCH) hint = "每次最多处理 " + MAX_BATCH + " 项";
                else for (FileInfo file : batch) if ((file.flags & op) == 0) {
                    hint = "所选文件中有不支持此操作的项目";
                    break;
                }
                if (hint != null) { Toast.makeText(activity, hint, Toast.LENGTH_SHORT).show(); return; }
                confirm(folder, batch, op, () -> choose(folder, files, checked));
            });
        }
    }

    private void confirm(Location folder, List<FileInfo> batch, int operation, Runnable edit) {
        String target = operation == MOVE ? "MW 待清理 " + UUID.randomUUID().toString().substring(0, 8) : null;
        StringBuilder text = new StringBuilder(target == null ? "永久删除，MW 无法恢复。请先确认没有需要保留的文件。"
            : "移入本目录下的新文件夹「" + target + "」。可手动移回，暂不释放空间。");
        text.append("\n\n").append(folder.id).append("\n");
        long bytes = 0;
        for (FileInfo file : batch) {
            text.append("\n").append(file.name).append("　").append(size(file.bytes));
            bytes += file.bytes;
        }
        long created = SystemClock.elapsedRealtime();
        AlertDialog review = show(new AlertDialog.Builder(activity)
            .setTitle("核对 " + batch.size() + " 项 · " + size(bytes)).setMessage(text)
            .setNegativeButton("返回修改", (d, w) -> edit.run())
            .setPositiveButton(target == null ? "永久删除" : "确认移入", (d, w) -> {
                if (closed || dialog != d || job != null) return;
                if (SystemClock.elapsedRealtime() - created > 300000) {
                    note("清单已超时，请重新选择目录。");
                    return;
                }
                run("正在核对并处理文件。停止后已处理的文件会保留改动。", true,
                    s -> folder.apply(batch, target, s), this::note);
            }));
        review.setCanceledOnTouchOutside(false);
    }
}
