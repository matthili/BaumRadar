package org.viennatools.mafue.baumradar.dataprocessor.utils;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A work folder for building publish artefacts <em>next to</em> the published
 * files instead of on top of them.
 *
 * <p>Everything a publish step produces (raw database, archive, signature, chunks)
 * is built inside {@code <outDir>/.staging/<name>/}. Only when the set is complete
 * does {@link #publish} swap it in: the files published so far move into a backup
 * folder, the new ones move into {@code outDir}. A step that fails before that —
 * while downloading, compressing, signing or splitting — therefore leaves the
 * published files exactly as they were. Before this class existed, the old archive
 * was deleted first and the new one written in its place, so a failure while
 * signing left a new archive next to the old signature.
 *
 * <p><b>What "in one step" means here:</b> an archive and its signature are separate
 * files, and a file system renames one file at a time. The swap is therefore a short
 * series of renames, not a single atomic operation. A rename that fails is retried
 * (Windows can lock a just-written file for a moment; this was seen as
 * ERROR_USER_MAPPED_FILE when signatures were written). If it keeps failing, the
 * renames already done are undone and the old files are back in place.
 * Only if that undo fails as well — or the process is killed in the middle of the
 * swap — do the old files remain in the backup folder. They are never deleted in
 * that case, and the next run for the same name refuses to start until someone has
 * looked at them.
 *
 * <p>A <em>family</em> is the group of files that belong to one published archive:
 * {@code <base>}, {@code <base>.sig} and the chunks {@code <base>.001},
 * {@code <base>.002}, … (see {@link Chunks}). Publishing replaces the whole family,
 * which also removes chunks left over from a larger earlier version.
 */
public final class Staging implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(Staging.class);

    /** Folder inside the output directory that holds all work folders (git-ignored). */
    public static final String ROOT = ".staging";

    /** Sub-folder of a work folder that takes the files being replaced. */
    private static final String BACKUPS = "previous";

    /** Marks a backup whose swap went through: its files are waste, not a rescue copy. */
    private static final String COMMITTED = ".committed";

    private static final int ATTEMPTS = 5;

    /** Moves one file. Tests replace it to make a particular move fail. */
    interface Mover {
        void move(Path from, Path to) throws IOException;
    }

    private final File outDir;
    private final File dir;
    /** Set when an undo failed: the backup then holds the only copy of the old files. */
    private boolean keepBackups;

    /**
     * Creates an empty work folder {@code <outDir>/.staging/<name>/}, clearing out
     * whatever a killed earlier run left there.
     *
     * @throws IOException if old published files are still waiting in a backup folder
     *                     of an interrupted swap, or the folder cannot be emptied
     */
    public Staging(File outDir, String name) throws IOException {
        this.outDir = outDir;
        this.dir = new File(new File(outDir, ROOT), name);

        File stranded = strandedBackup();
        if (stranded != null) {
            throw new IOException("An earlier publish of '" + name + "' was interrupted: the previously "
                    + "published files are still in " + stranded.getAbsolutePath() + ". Move them back to "
                    + outDir.getAbsolutePath() + " (or delete that folder if the published files are complete), "
                    + "then run again.");
        }
        if (!deleteTree(dir)) {
            throw new IOException("Could not empty the work folder " + dir.getAbsolutePath());
        }
        Files.createDirectories(dir.toPath());
    }

    /** The work folder itself. */
    public File dir() {
        return dir;
    }

    /** A file inside the work folder. */
    public File file(String name) {
        return new File(dir, name);
    }

    /**
     * Replaces the published family of {@code baseName} with the one built in this
     * work folder. The work folder must hold a signature and the data it signs (the
     * archive or its chunks); otherwise nothing is touched.
     *
     * @throws IOException if the family is incomplete or the swap failed. Unless the
     *                     message says otherwise, the published files are unchanged.
     */
    public void publish(String baseName) throws IOException {
        publish(baseName, Staging::moveWithRetry);
    }

    void publish(String baseName, Mover mover) throws IOException {
        List<File> fresh = family(dir, baseName);
        boolean hasSignature = fresh.stream().anyMatch(f -> f.getName().equals(baseName + ".sig"));
        if (!hasSignature || fresh.size() < 2) {
            throw new IOException("Nothing complete to publish for " + baseName + ": expected the archive "
                    + "(or its chunks) and " + baseName + ".sig in " + dir.getAbsolutePath());
        }
        List<File> old = family(outDir, baseName);
        File backup = new File(new File(dir, BACKUPS), baseName);
        Files.createDirectories(backup.toPath());

        List<File> movedOut = new ArrayList<>();
        List<File> movedIn = new ArrayList<>();
        try {
            for (File f : old) {
                mover.move(f.toPath(), new File(backup, f.getName()).toPath());
                movedOut.add(f);
            }
            // Sorted by name, so the signature goes in last.
            for (File f : fresh) {
                File target = new File(outDir, f.getName());
                mover.move(f.toPath(), target.toPath());
                movedIn.add(target);
            }
        } catch (IOException | RuntimeException e) {
            undo(baseName, backup, movedOut, movedIn, mover, e);
            throw e;
        }

        // The swap went through; the backup is waste from here on.
        if (!deleteTree(backup)) {
            try {
                new File(backup, COMMITTED).createNewFile();
            } catch (IOException ignored) {
                // Without the marker the next run stops and asks; nothing is lost.
            }
            logger.warn("Published {}, but could not remove the replaced files in {}",
                    baseName, backup.getAbsolutePath());
        }
    }

    /** Puts the published family back the way it was before a failed swap. */
    private void undo(String baseName, File backup, List<File> movedOut, List<File> movedIn,
                      Mover mover, Exception cause) throws IOException {
        boolean restored = true;
        for (File f : movedIn) {
            if (!deleteWithRetry(f)) restored = false;
        }
        for (File f : movedOut) {
            try {
                mover.move(new File(backup, f.getName()).toPath(), f.toPath());
            } catch (IOException | RuntimeException e) {
                restored = false;
                logger.error("Could not move {} back to {}: {}", f.getName(), outDir.getAbsolutePath(), e.getMessage());
            }
        }
        if (restored) {
            deleteTree(backup);
            return;
        }
        keepBackups = true;
        throw new IOException("Publishing " + baseName + " failed (" + cause.getMessage() + ") and the previous "
                + "files could not all be put back. They are kept in " + backup.getAbsolutePath()
                + " — move them back to " + outDir.getAbsolutePath() + " by hand.", cause);
    }

    /**
     * Removes the work folder. If an undo failed, the backup folder stays — it then
     * holds the only copy of the previously published files.
     */
    @Override
    public void close() {
        if (keepBackups) {
            File[] children = dir.listFiles();
            if (children != null) {
                for (File c : children) {
                    if (!c.getName().equals(BACKUPS)) deleteTree(c);
                }
            }
            return;
        }
        if (!deleteTree(dir)) {
            logger.warn("Could not remove the work folder {}", dir.getAbsolutePath());
        }
    }

    /**
     * Removes {@code <outDir>/.staging} once it is empty. Called at the end of a run
     * rather than from {@link #close()}, because cities are built in parallel and
     * share that folder.
     *
     * @return the names of the work folders still in there — left by a run that was
     *         killed, or kept on purpose after a swap that could not be undone. They
     *         are not removed here: a work folder is only ever cleared by the next
     *         run of the same name, so that two runs never clear each other's work.
     */
    public static List<String> removeRootIfEmpty(File outDir) {
        File root = new File(outDir, ROOT);
        String[] rest = root.list();
        if (rest == null) return List.of();
        if (rest.length == 0) {
            root.delete();
            return List.of();
        }
        Arrays.sort(rest);
        return Arrays.asList(rest);
    }

    /**
     * Writes {@code target} by moving the finished {@code tmp} over it, so a reader —
     * or a crash — never sees a half-written file. Retries like every other move here.
     */
    public static void replaceFile(File tmp, File target) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                try {
                    // Whether an atomic move replaces an existing target is up to the
                    // platform (Files.move); where it does not, replace the plain way.
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException | FileAlreadyExistsException e) {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (IOException e) {
                last = e;
                pause(attempt);
            }
        }
        throw last;
    }

    // --- helpers ---------------------------------------------------------------

    /** The files of one published archive in {@code folder}, sorted by name. */
    static List<File> family(File folder, String baseName) {
        Pattern chunk = Pattern.compile(Pattern.quote(baseName) + "\\.\\d{3}");
        File[] files = folder.listFiles(f -> f.isFile() && (f.getName().equals(baseName)
                || f.getName().equals(baseName + ".sig")
                || chunk.matcher(f.getName()).matches()));
        List<File> result = new ArrayList<>();
        if (files != null) result.addAll(Arrays.asList(files));
        result.sort(Comparator.comparing(File::getName));
        return result;
    }

    /** A backup folder that still holds old published files of an unfinished swap, or {@code null}. */
    private File strandedBackup() {
        File[] backups = new File(dir, BACKUPS).listFiles(File::isDirectory);
        if (backups == null) return null;
        for (File b : backups) {
            String[] content = b.list();
            if (content != null && content.length > 0 && !new File(b, COMMITTED).exists()) return b;
        }
        return null;
    }

    private static void moveWithRetry(Path from, Path to) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                try {
                    Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(from, to);
                }
                return;
            } catch (IOException e) {
                last = e;
                pause(attempt);
            }
        }
        throw last;
    }

    private static boolean deleteWithRetry(File f) {
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            if (f.delete() || !f.exists()) return true;
            pause(attempt);
        }
        return false;
    }

    /** Deletes a file or a folder with everything in it; {@code true} if nothing is left. */
    private static boolean deleteTree(File f) {
        if (!f.exists()) return true;
        boolean clean = true;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) clean &= deleteTree(c);
        }
        // A folder that still has content cannot go; retrying would only wait.
        return clean && deleteWithRetry(f);
    }

    /** Growing pause between attempts — the same steps the signature write already uses. */
    private static void pause(int attempt) {
        if (attempt >= ATTEMPTS) return;
        try {
            Thread.sleep(500L * attempt);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
