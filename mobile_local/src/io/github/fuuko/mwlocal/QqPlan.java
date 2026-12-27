package io.github.fuuko.mwlocal;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BooleanSupplier;

/** One task, one short-lived inventory, one native user decision. No model-specified paths or actions. */
final class QqPlan {
    final QqScan scan;
    final String task;
    final long expires;
    private boolean claimed, applied;

    QqPlan(QqScan scan, String task, long now) {
        this.scan = scan;
        this.task = task;
        this.expires = now + 300000L;
    }

    synchronized void claim(String owner, String id, long now) throws IOException {
        if (claimed || !task.equals(owner) || !scan.id.equals(id) || now >= expires)
            throw new IOException("这份 QQ 清单已失效或属于其他任务，请重新扫描");
        claimed = true;
    }

    private boolean verified(QqScan.Entry f, BooleanSupplier cancelled) throws IOException {
        return f.eligible && f.unchanged(scan.base, cancelled)
            && (f.keeper != null ? f.keeper.unchanged(scan.base, cancelled) : f.temporary);
    }

    synchronized JSONObject apply(BitSet chosen, boolean delete, BooleanSupplier stop)
            throws IOException, JSONException {
        if (!claimed || applied || chosen.isEmpty() || chosen.length() > scan.candidates.size())
            throw new IOException("请先在手机上核对待处理项");
        applied = true;
        Set<Path> prepared = new HashSet<>();
        String folder = "MW待清理-" + UUID.randomUUID().toString().substring(0, 12);
        int removed = 0, held = 0;
        long deletedBytes = 0, heldBytes = 0;
        for (int i = chosen.nextSetBit(0); i >= 0 && !stop.getAsBoolean(); i = chosen.nextSetBit(i + 1)) {
            QqScan.Entry f = scan.candidates.get(i);
            try {
                // A sole temporary file can only be moved. Never unlink the only known copy.
                if ((delete && f.keeper == null) || !verified(f, stop) || stop.getAsBoolean()) continue;
                Path dest = f.path.getParent().resolve(folder);
                if (!prepared.contains(dest)) {
                    Files.createDirectory(dest);
                    prepared.add(dest);
                }
                Path item = dest.resolve(f.path.getFileName());
                if (!QqScan.safeDirectory(scan.base, dest) || stop.getAsBoolean()) continue;
                // Never replace an existing file. Recheck identity and contents after moving,
                // and again verify the retained original before removing the staged copy.
                Files.move(f.path, item);
                held++;
                heldBytes += f.size;
                if (delete && !stop.getAsBoolean() && f.keeper.unchanged(scan.base, stop)
                        && Arrays.equals(f.digest, f.hash(scan.base, item, stop)) && !stop.getAsBoolean()) {
                    Files.delete(item);
                    held--;
                    heldBytes -= f.size;
                    removed++;
                    deletedBytes += f.size;
                }
            } catch (IOException | SecurityException changed) {
                // Never fall back to an unchecked deletion. A staged copy stays in the named folder.
            }
        }
        if (delete) for (Path dir : prepared) {
            try { if (QqScan.safeDirectory(scan.base, dir)) Files.delete(dir); }
            catch (IOException | SecurityException ignored) { /* nonempty or no longer ours */ }
        }
        int skipped = chosen.cardinality() - removed - held;
        return new JSONObject().put("ok", skipped == 0 && (!delete || held == 0))
            .put("confirmed", true).put("stopped", stop.getAsBoolean()).put("selected", chosen.cardinality())
            .put("deleted", removed).put("deletedBytes", deletedBytes).put("moved", held).put("movedBytes", heldBytes)
            .put("skipped", skipped).put("notice", (held > 0 ? "已移动项仍占用空间，可从原目录下的 " + folder + " 移回。" : "")
                + (delete ? "删除项无法撤销。" : "") + (skipped > 0 || (delete && held > 0) ?
                "部分文件变化、受限或已停止，未按原计划处理，不会自动重试。" : ""));
    }
}
