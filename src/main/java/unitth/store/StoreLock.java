/*
 * MIT License - see LICENSE.txt
 */
package unitth.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Exclusive lock on a run store file: the file <code>&lt;file&gt;.lock</code>,
 * created atomically and removed afterwards, so concurrent processes,
 * containers and threads updating the same store do not lose each other's
 * runs. OS file locks are not used: other hosts or containers on a shared
 * file system (NFS, Docker bind mount) may not see them.
 */
public final class StoreLock {

	private static final long LOCK_RETRY_MILLIS = 100;
	/* Ingest takes seconds; a lock this old was left by a crashed run. */
	private static final long STALE_LOCK_MILLIS = 10L * 60 * 1000;
	private static final String INTERRUPTED = "Interrupted while waiting for the run store lock";
	/* The lock file is shared across processes; threads of one JVM are serialised here first. */
	private static final Map<Path, ReentrantLock> JVM_LOCKS = new ConcurrentHashMap<>();

	/** Work done while holding the store lock. */
	@FunctionalInterface
	public interface LockedBody<T> {
		T run() throws IOException;
	}

	/** Thrown when the store lock could not be taken in time. */
	public static final class LockTimeoutException extends IOException {
		private static final long serialVersionUID = 1L;

		LockTimeoutException(String message) {
			super(message);
		}
	}

	private StoreLock() {
	}

	/**
	 * Runs <code>body</code> while holding the lock of <code>file</code>.
	 *
	 * @throws LockTimeoutException
	 *             if the lock was not acquired within <code>timeout</code>.
	 */
	public static <T> T locked(Path file, Duration timeout, LockedBody<T> body) throws IOException {
		Path abs = file.toAbsolutePath().normalize();
		long deadline = System.nanoTime() + timeout.toNanos();
		ReentrantLock jvmLock = JVM_LOCKS.computeIfAbsent(abs, p -> new ReentrantLock());
		try {
			if (!jvmLock.tryLock(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
				throw timeout(abs, timeout);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException(INTERRUPTED, e);
		}
		try {
			return withFileLock(abs, deadline, timeout, body);
		} finally {
			jvmLock.unlock();
		}
	}

	private static <T> T withFileLock(Path abs, long deadline, Duration timeout, LockedBody<T> body)
			throws IOException {
		Files.createDirectories(abs.getParent());
		Path lockFile = abs.resolveSibling(abs.getFileName() + ".lock");
		String token = ProcessHandle.current().pid() + "@" + UUID.randomUUID();
		while (!tryCreate(lockFile, token)) {
			if (System.nanoTime() >= deadline) {
				throw timeout(abs, timeout);
			}
			breakIfStale(lockFile);
			sleep();
		}
		try {
			return body.run();
		} finally {
			release(lockFile, token);
		}
	}

	/* Exclusive creation is atomic on local and shared file systems, unlike OS file locks. */
	private static boolean tryCreate(Path lockFile, String token) throws IOException {
		try {
			Files.writeString(lockFile, token, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW,
					StandardOpenOption.WRITE);
			return true;
		} catch (FileAlreadyExistsException e) {
			return false;
		}
	}

	/* A lock left by a crashed run is taken over by exactly one waiter (atomic rename). */
	private static void breakIfStale(Path lockFile) {
		try {
			long age = System.currentTimeMillis() - Files.getLastModifiedTime(lockFile).toMillis();
			if (age > STALE_LOCK_MILLIS) {
				Path taken = lockFile.resolveSibling(lockFile.getFileName() + ".stale-" + UUID.randomUUID());
				Files.move(lockFile, taken, StandardCopyOption.ATOMIC_MOVE);
				Files.deleteIfExists(taken);
			}
		} catch (IOException e) {
			// released or taken over by another waiter meanwhile: retry normally
		}
	}

	private static void release(Path lockFile, String token) throws IOException {
		try {
			if (token.equals(Files.readString(lockFile, StandardCharsets.UTF_8))) {
				Files.delete(lockFile);
			}
		} catch (NoSuchFileException e) {
			// taken over as stale: nothing to release
		}
	}

	private static void sleep() throws IOException {
		try {
			Thread.sleep(LOCK_RETRY_MILLIS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException(INTERRUPTED, e);
		}
	}

	private static LockTimeoutException timeout(Path file, Duration timeout) {
		return new LockTimeoutException("Run store '" + file + "' is locked by another run, gave up after "
				+ timeout.toSeconds() + " s");
	}
}
