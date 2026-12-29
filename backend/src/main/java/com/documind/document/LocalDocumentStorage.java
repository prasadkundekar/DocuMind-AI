package com.documind.document;

import com.documind.common.InvalidInputException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Local filesystem implementation of {@link DocumentStorage} using an explicit staging directory,
 * streaming SHA-256 hashing with overflow-safe mid-stream size enforcement, fail-closed hard-link
 * promotion without overwriting existing objects, restrictive POSIX permissions where supported,
 * and strict path-traversal and symlink guards.
 */
public class LocalDocumentStorage implements DocumentStorage {
    private static final Logger log = LoggerFactory.getLogger(LocalDocumentStorage.class);
    private static final int BUFFER_SIZE = 8192;
    private static final String STAGING_DIR_NAME = ".staging";
    private static final Pattern STORAGE_KEY_PATTERN = Pattern.compile(
            "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/\\d{4}/\\d{2}/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(pdf|docx|txt)$");

    private static final boolean POSIX_SUPPORTED =
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    private static final Set<PosixFilePermission> OWNER_DIR_PERMS =
            PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> OWNER_FILE_PERMS =
            PosixFilePermissions.fromString("rw-------");
    private static final FileAttribute<Set<PosixFilePermission>> OWNER_DIR_ATTR =
            PosixFilePermissions.asFileAttribute(OWNER_DIR_PERMS);
    private static final FileAttribute<Set<PosixFilePermission>> OWNER_FILE_ATTR =
            PosixFilePermissions.asFileAttribute(OWNER_FILE_PERMS);

    private final Path rootDir;
    private final Path stagingDir;
    private final LinkOps linkOps;

    @FunctionalInterface
    interface LinkCreator {
        void createLink(Path target, Path existing) throws IOException;
    }

    @FunctionalInterface
    interface StagingUnlinker {
        void unlink(Path stagingFile) throws IOException;
    }

    record LinkOps(LinkCreator creator, StagingUnlinker unlinker) {
        static final LinkOps DEFAULT = new LinkOps(Files::createLink, Files::deleteIfExists);
    }

    public LocalDocumentStorage(StorageProperties properties) {
        this(Path.of(properties.rootPath()), LinkOps.DEFAULT);
    }

    public LocalDocumentStorage(Path configuredRoot) {
        this(configuredRoot, LinkOps.DEFAULT);
    }

    LocalDocumentStorage(Path configuredRoot, LinkOps linkOps) {
        this.linkOps = linkOps;
        try {
            Path normalized = configuredRoot.toAbsolutePath().normalize();
            ensureDirRestricted(normalized);
            this.rootDir = normalized.toRealPath();
            this.stagingDir = this.rootDir.resolve(STAGING_DIR_NAME);
            if (Files.isSymbolicLink(this.stagingDir)) {
                throw new StorageException("Staging directory must not be a symbolic link.");
            }
            ensureDirRestricted(this.stagingDir);
        } catch (IOException ex) {
            throw new StorageException("Failed to initialize document storage directory.", ex);
        }
    }

    /** Generates an opaque, collision-free storage key using only verified canonical extension. */
    public static String generateStorageKey(UUID ownerId, int year, int month, String canonicalExtension) {
        String key = String.format("%s/%04d/%02d/%s.%s", ownerId, year, month, UUID.randomUUID(), canonicalExtension);
        validateStorageKey(key);
        return key;
    }

    static boolean isPosixSupported() {
        return POSIX_SUPPORTED;
    }

    @Override
    public StagedObject stage(InputStream content, long maxBytes) {
        if (content == null) {
            throw new InvalidInputException("File content is required.");
        }
        if (maxBytes <= 0 || maxBytes > StorageProperties.DEFAULT_MAX_FILE_BYTES) {
            throw new InvalidInputException(
                    "Maximum file size must be between 1 and " + StorageProperties.DEFAULT_MAX_FILE_BYTES + " bytes.");
        }

        String stagingId = UUID.randomUUID().toString();
        Path tempFile = stagingDir.resolve(stagingId + ".part");
        ensureInside(stagingDir, tempFile);

        MessageDigest sha256 = sha256Digest();
        long totalBytes = 0L;
        boolean completed = false;

        try (OutputStream out = openRestrictedNewFile(tempFile);
                DigestInputStream digestIn = new DigestInputStream(content, sha256)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            while (true) {
                long remaining = maxBytes - totalBytes;
                // Overflow-safe: when remaining < buffer.length, remaining + 1 is strictly in [1, buffer.length].
                int toRead = remaining < buffer.length ? (int) remaining + 1 : buffer.length;
                int read = digestIn.read(buffer, 0, toRead);
                if (read == -1) {
                    break;
                }
                totalBytes += read;
                if (totalBytes > maxBytes) {
                    throw new DocumentTooLargeException("File exceeds the maximum allowed size of 25 MiB.");
                }
                out.write(buffer, 0, read);
            }
            if (totalBytes == 0L) {
                throw new InvalidInputException("File must not be empty.");
            }
            out.flush();
            completed = true;
            String hexDigest = HexFormat.of().formatHex(sha256.digest());
            return new LocalStagedObject(this, stagingId, tempFile, totalBytes, hexDigest);
        } catch (IOException ex) {
            throw new StorageException("Failed to stage uploaded file.", ex);
        } finally {
            if (!completed) {
                deleteQuietly(tempFile);
            }
        }
    }

    @Override
    public void promote(StagedObject staged, String storageKey) {
        LocalStagedObject local = requireOwnedStaged(staged);
        synchronized (local) {
            if (local.isClosed()) {
                throw new StorageException("Staged object has already been closed.");
            }
            if (local.isPromoted()) {
                throw new StorageException("Staged object has already been promoted.");
            }

            Path target = resolveSafeTarget(storageKey);
            ensureNoSymlinks(rootDir, target);

            try {
                createSubdirectoriesRestricted(rootDir, target.getParent());
                ensureNoSymlinks(rootDir, target);

                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new StorageObjectAlreadyExistsException("Destination storage object already exists.");
                }

                // Fail-closed: hard link is atomic and never overwrites on NTFS or POSIX.
                // No fallback to ATOMIC_MOVE, whose overwrite semantics vary by filesystem.
                try {
                    linkOps.creator().createLink(target, local.path);
                } catch (UnsupportedOperationException ex) {
                    throw new StorageException(
                            "Collision-safe atomic promotion requires hard-link support on this filesystem.", ex);
                }

                // Target link now exists: mark promoted immediately so close() never deletes it.
                local.markPromoted();

                try {
                    linkOps.unlinker().unlink(local.path);
                } catch (IOException cleanupEx) {
                    log.warn(
                            "Failed to remove staging link after promotion for stagingId={}; reconciliation will clean it up",
                            local.stagingId,
                            cleanupEx);
                }
            } catch (FileAlreadyExistsException ex) {
                throw new StorageObjectAlreadyExistsException("Destination storage object already exists.", ex);
            } catch (IOException ex) {
                throw new StorageException("Failed to promote staged document.", ex);
            }
        }
    }

    @Override
    public InputStream open(String storageKey) {
        Path target = resolveSafeTarget(storageKey);
        ensureNoSymlinks(rootDir, target);
        try {
            return Files.newInputStream(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException ex) {
            throw new StorageException("Failed to open stored document.", ex);
        }
    }

    @Override
    public void delete(String storageKey) {
        Path target = resolveSafeTarget(storageKey);
        ensureNoSymlinks(rootDir, target);
        try {
            Files.deleteIfExists(target);
        } catch (IOException ex) {
            throw new StorageException("Failed to delete stored document.", ex);
        }
    }

    @Override
    public void discard(StagedObject staged) {
        if (staged == null) {
            return;
        }
        staged.close();
    }

    private LocalStagedObject requireOwnedStaged(StagedObject staged) {
        if (!(staged instanceof LocalStagedObject local) || local.owner != this) {
            throw new StorageException("Invalid staged object instance.");
        }
        return local;
    }

    private Path resolveSafeTarget(String storageKey) {
        validateStorageKey(storageKey);
        Path target = rootDir.resolve(storageKey).normalize();
        ensureInside(rootDir, target);
        if (target.startsWith(stagingDir)) {
            throw new StorageException("Storage key must not target the staging directory.");
        }
        return target;
    }

    static void validateStorageKey(String storageKey) {
        if (storageKey == null || !STORAGE_KEY_PATTERN.matcher(storageKey).matches()) {
            throw new StorageException("Invalid storage key format.");
        }
    }

    private static OutputStream openRestrictedNewFile(Path tempFile) throws IOException {
        Set<StandardOpenOption> options = EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        FileChannel channel = POSIX_SUPPORTED
                ? FileChannel.open(tempFile, options, OWNER_FILE_ATTR)
                : FileChannel.open(tempFile, options);
        return Channels.newOutputStream(channel);
    }

    private static void ensureDirRestricted(Path dir) throws IOException {
        if (POSIX_SUPPORTED) {
            if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(dir);
            }
            if (!Files.isSymbolicLink(dir)) {
                Files.setPosixFilePermissions(dir, OWNER_DIR_PERMS);
            }
        } else {
            Files.createDirectories(dir);
        }
    }

    /** Creates subdirectories strictly under {@code root} and applies owner-only POSIX perms to each. */
    private static void createSubdirectoriesRestricted(Path root, Path targetDir) throws IOException {
        ensureInside(root, targetDir);
        Path relative = root.relativize(targetDir);
        Path current = root;
        for (Path segment : relative) {
            current = current.resolve(segment);
            if (Files.isSymbolicLink(current)) {
                throw new StorageException("Symbolic links are not permitted in document storage.");
            }
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (POSIX_SUPPORTED) {
                    Files.createDirectory(current, OWNER_DIR_ATTR);
                } else {
                    Files.createDirectory(current);
                }
            }
        }
    }

    private static void ensureInside(Path base, Path candidate) {
        if (!candidate.toAbsolutePath().normalize().startsWith(base)) {
            throw new StorageException("Resolved path escapes storage root.");
        }
    }

    private static void ensureNoSymlinks(Path root, Path target) {
        Path relative = root.relativize(target);
        Path current = root;
        for (Path segment : relative) {
            current = current.resolve(segment);
            if (Files.isSymbolicLink(current)) {
                throw new StorageException("Symbolic links are not permitted in document storage.");
            }
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ex) {
            log.warn("Failed to remove temporary staging file", ex);
        }
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is required but unavailable.", ex);
        }
    }

    private static final class LocalStagedObject implements StagedObject {
        private final LocalDocumentStorage owner;
        private final String stagingId;
        private final Path path;
        private final long sizeBytes;
        private final String sha256;
        private boolean promoted;
        private boolean closed;

        private LocalStagedObject(
                LocalDocumentStorage owner, String stagingId, Path path, long sizeBytes, String sha256) {
            this.owner = owner;
            this.stagingId = stagingId;
            this.path = path;
            this.sizeBytes = sizeBytes;
            this.sha256 = sha256;
        }

        @Override
        public String stagingId() {
            return stagingId;
        }

        @Override
        public long sizeBytes() {
            return sizeBytes;
        }

        @Override
        public String sha256() {
            return sha256;
        }

        @Override
        public synchronized boolean isPromoted() {
            return promoted;
        }

        synchronized boolean isClosed() {
            return closed;
        }

        synchronized void markPromoted() {
            this.promoted = true;
        }

        @Override
        public synchronized InputStream openStream() {
            if (closed || promoted) {
                throw new StorageException("Staged object is no longer readable.");
            }
            try {
                return Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException ex) {
                throw new StorageException("Failed to read staged document.", ex);
            }
        }

        @Override
        public synchronized void inspectArchive(int maxEntries, ArchiveInspector inspector) {
            if (maxEntries <= 0) {
                throw new InvalidInputException("Maximum archive entry count must be positive.");
            }
            if (closed || promoted) {
                throw new StorageException("Staged object is no longer readable.");
            }
            if (Files.isSymbolicLink(path)) {
                throw new StorageException("Symbolic links are not permitted in document storage.");
            }
            try (ZipFile zip = new ZipFile(path.toFile())) {
                List<ArchiveEntryInfo> entries = new ArrayList<>(Math.min(maxEntries, 64));
                Enumeration<? extends ZipEntry> enumeration = zip.entries();
                while (enumeration.hasMoreElements()) {
                    if (entries.size() >= maxEntries) {
                        throw new UnsupportedDocumentException("DOCX archive exceeds the maximum allowed entry count.");
                    }
                    ZipEntry entry = enumeration.nextElement();
                    entries.add(new ArchiveEntryInfo(
                            entry.getName(), entry.getCompressedSize(), entry.getSize(), entry.isDirectory()));
                }
                inspector.inspect(new ArchiveView() {
                    @Override
                    public List<ArchiveEntryInfo> entries() {
                        return entries;
                    }

                    @Override
                    public InputStream openEntry(ArchiveEntryInfo entry) {
                        ZipEntry zipEntry = zip.getEntry(entry.name());
                        if (zipEntry == null) {
                            throw new UnsupportedDocumentException("Archive entry could not be read.");
                        }
                        try {
                            return zip.getInputStream(zipEntry);
                        } catch (IOException ex) {
                            throw new UnsupportedDocumentException("DOCX archive entry is unreadable or corrupted.");
                        }
                    }
                });
            } catch (UnsupportedDocumentException ex) {
                throw ex;
            } catch (IOException ex) {
                throw new UnsupportedDocumentException("File is not a valid DOCX archive.");
            }
        }

        @Override
        public synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (!promoted) {
                deleteQuietly(path);
            }
        }
    }
}
