package de.gesellix.docker.client.filesocket;

import static com.sun.jna.platform.win32.WinBase.INVALID_HANDLE_VALUE;

import java.io.IOException;
import java.lang.ref.Reference;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinError;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.platform.win32.WinNT.HANDLE;
import com.sun.jna.ptr.IntByReference;

public final class NamedPipeUtils {

  private static final Logger log = LoggerFactory.getLogger(NamedPipeUtils.class);

  /**
   * How long to wait for a pipe that doesn't exist (yet) when the caller sets no connect timeout (0).
   * Without this cap, connecting to a server that isn't running (e.g. a stopped Docker engine) would block forever.
   */
  public static final int DEFAULT_NOT_FOUND_TIMEOUT_MS = 10_000;

  private NamedPipeUtils() {
  }

  /**
   * @param totalTimeoutMs   overall deadline for the connect attempt, e.g. 15000. 0 means wait indefinitely for a
   *                         busy pipe, but at most {@link #DEFAULT_NOT_FOUND_TIMEOUT_MS} for a pipe that doesn't exist.
   * @param busyWaitCapMs    cap for a single WaitNamedPipe call, e.g. 2000
   * @param notFoundBaseSleepMs initial backoff while the pipe doesn't exist yet, e.g. 50
   */
  public static WinNT.HANDLE connect(
      String path,
      int totalTimeoutMs,
      int busyWaitCapMs,
      int notFoundBaseSleepMs
  ) throws IOException {
    final long deadline = totalTimeoutMs == 0
        ? Long.MAX_VALUE
        : System.nanoTime() + (long) totalTimeoutMs * 1_000_000L;
    final long notFoundDeadline = totalTimeoutMs == 0
        ? System.nanoTime() + (long) DEFAULT_NOT_FOUND_TIMEOUT_MS * 1_000_000L
        : deadline;
    int notFoundBackoff = notFoundBaseSleepMs;
    WinNT.HANDLE h;

    while (true) {
      h = Kernel32.INSTANCE.CreateFile(
          path,
          WinNT.GENERIC_READ | WinNT.GENERIC_WRITE,
          0,
          null,
          WinNT.OPEN_EXISTING,
          WinNT.FILE_FLAG_OVERLAPPED,
          null
      );

      if (!WinBase.INVALID_HANDLE_VALUE.equals(h)) {
        // connected, handle can be used for overlapped I/O right away
        log.debug("connected");
        return h;
      }

      int err = Kernel32.INSTANCE.GetLastError();
      long remainingMs = deadline == Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(0, (deadline - System.nanoTime()) / 1_000_000L);
      if (remainingMs == 0) {
        throw new SocketTimeoutException("Connect timed out after " + totalTimeoutMs + "ms; last error=" + err);
      }

      if (err == WinError.ERROR_PIPE_BUSY) {
        log.debug("Pipe busy; last error={}", err);
        // wait, but at most busyWaitCapMs and never longer than the remaining time
        int to = (int) Math.min(remainingMs, busyWaitCapMs);
        boolean ok = Kernel32.INSTANCE.WaitNamedPipe(path, to);
        if (!ok) {
          int e2 = Kernel32.INSTANCE.GetLastError();
          if (e2 == WinError.ERROR_SEM_TIMEOUT && (deadline == Long.MAX_VALUE || (deadline - System.nanoTime()) > 0)) {
            log.debug("Retry wait; last error={}", err);
            continue; // time remaining -> retry
          }
          throw new IOException("WaitNamedPipe failed: " + e2);
        }
        // try again afterward
        continue;
      }

      if (err == WinError.ERROR_FILE_NOT_FOUND) {
        log.debug("File not found; last error={}", err);
        long notFoundRemainingMs = Math.max(0, (notFoundDeadline - System.nanoTime()) / 1_000_000L);
        if (notFoundRemainingMs == 0) {
          throw new SocketTimeoutException("Named pipe " + path + " not found within "
              + (totalTimeoutMs == 0 ? DEFAULT_NOT_FOUND_TIMEOUT_MS : totalTimeoutMs) + "ms; last error=" + err);
        }
        // server hasn't created the pipe yet -> short, exponential backoff
        long sleepMs = Math.min(notFoundBackoff, notFoundRemainingMs);
        try {
          Thread.sleep(sleepMs);
        }
        catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          throw new InterruptedIOException("Interrupted while waiting for pipe");
        }
        notFoundBackoff = Math.min(notFoundBackoff * 2, 250); // cap at 250ms
        continue;
      }

      // any other error -> fail immediately
      throw new IOException("CreateFile failed: " + err);
    }
  }

  /**
   * Overlapped read. Returns the number of bytes read (&gt;= 1), or -1 on EOF (peer closed the pipe).
   * Throws {@link SocketTimeoutException} if no data arrived within {@code timeoutMillis}, or {@link IOException}
   * on any other I/O failure.
   * <p>
   * The failure is classified right here, at the point where it happens, rather than leaving the caller to
   * re-inspect {@code GetLastError()} afterward -- by then, other successful native calls (e.g. closing the
   * event handle) may already have overwritten it.
   */
  public static int readOverlapped(WinNT.HANDLE handle, byte[] buf, int timeoutMillis) throws IOException {
    if (buf.length == 0) {
      return 0;
    }
    WinNT.HANDLE evt = Kernel32.INSTANCE.CreateEvent(null, false, false, null);
    if (evt == null || WinBase.INVALID_HANDLE_VALUE.equals(evt)) {
      throw new IOException("CreateEvent failed: " + Kernel32.INSTANCE.GetLastError());
    }

    // Both the data buffer and the OVERLAPPED struct must stay at a stable native address until the I/O has
    // completed, because the kernel writes into them asynchronously. A plain byte[] doesn't qualify: JNA only
    // copies/pins it for the duration of the ReadFile() call itself, so a pending read would land in memory
    // that has already been released (and the data would never reach buf).
    Memory nativeBuf = new Memory(buf.length);
    WinBase.OVERLAPPED overlapped = newOverlapped(evt);
    // Only ever pass the raw pointer to native calls: passing the Structure makes JNA auto-write its (stale)
    // Java-side fields back into native memory before each call, which would clobber the completion status
    // the kernel has written in the meantime -- e.g. resetting Internal to STATUS_PENDING, which makes
    // GetOverlappedResult report ERROR_IO_INCOMPLETE (bWait=false) or wait forever on the auto-reset event
    // that has already been consumed (bWait=true).
    Pointer ol = overlapped.getPointer();

    try {
      IntByReference bytesRead = new IntByReference();
      boolean ok = ExtendedKernel32.INSTANCE.ReadFile(handle, nativeBuf, buf.length, null, ol);
      if (!ok) {
        int err = Kernel32.INSTANCE.GetLastError();
        if (err != WinError.ERROR_IO_PENDING) {
          if (isPeerClosed(err)) {
            return -1; // EOF: pipe closed by peer
          }
          throw new IOException("ReadFile failed: " + err);
        }

        WaitResult wait = awaitEvent(evt, timeoutMillis);
        if (wait != WaitResult.SIGNALED) {
          // Give up waiting and cancel the still-pending read. CancelIoEx only *requests* cancellation, so we
          // must block until the operation has truly settled (GetOverlappedResult with bWait=true) before the
          // native memory becomes eligible for GC.
          ExtendedKernel32.INSTANCE.CancelIoEx(handle, ol);
          if (ExtendedKernel32.INSTANCE.GetOverlappedResult(handle, ol, bytesRead, true) && bytesRead.getValue() > 0) {
            // the read completed just before the cancellation took effect: don't drop the data
            return copyRead(nativeBuf, buf, bytesRead.getValue());
          }
          throw waitFailure(wait, "Named pipe read", timeoutMillis);
        }
      }

      // The operation is done (synchronous ReadFile) or its event is signaled, so this doesn't block.
      if (!ExtendedKernel32.INSTANCE.GetOverlappedResult(handle, ol, bytesRead, true)) {
        int err = Kernel32.INSTANCE.GetLastError();
        if (err == WinError.ERROR_OPERATION_ABORTED) {
          return -1; // EOF: read was cancelled, e.g. via CancelIoEx() during close()
        }
        if (isPeerClosed(err)) {
          return -1; // EOF: pipe closed by peer
        }
        throw new IOException("GetOverlappedResult(read) failed: " + err);
      }

      int n = bytesRead.getValue();
      log.debug("Bytes read: {}", n);
      return n == 0 ? -1 : copyRead(nativeBuf, buf, n); // 0 bytes on a message-mode pipe read signals EOF
    }
    finally {
      closeHandle(evt);
      Reference.reachabilityFence(overlapped);
      Reference.reachabilityFence(nativeBuf);
    }
  }

  /**
   * Overlapped write: writes buf[0..len) in full, or throws on timeout/error. Honors partial writes and
   * uses an overall deadline (timeoutMs). timeoutMs == 0 means wait indefinitely.
   */
  public static void writeOverlapped(WinNT.HANDLE handle, byte[] buf, int len, int timeoutMs) throws IOException {
    if (len < 0 || len > buf.length) {
      throw new IllegalArgumentException("len out of range");
    }
    if (len == 0) {
      return;
    }

    final long deadline = timeoutMs == 0 ? Long.MAX_VALUE : System.nanoTime() + (long) timeoutMs * 1_000_000L;

    // see readOverlapped() on why the data has to live in native memory for overlapped I/O
    Memory nativeBuf = new Memory(len);
    nativeBuf.write(0, buf, 0, len);

    int totalWritten = 0;

    while (totalWritten < len) {
      int waitMillis;
      if (deadline == Long.MAX_VALUE) {
        waitMillis = 0; // wait indefinitely
      }
      else {
        long remainingMs = (deadline - System.nanoTime()) / 1_000_000L;
        if (remainingMs <= 0) {
          throw new SocketTimeoutException("writeOverlapped: overall timeout after " + timeoutMs + "ms; written=" + totalWritten + "/" + len);
        }
        waitMillis = (int) Math.min(Integer.MAX_VALUE - 1, remainingMs);
      }

      WinNT.HANDLE evt = Kernel32.INSTANCE.CreateEvent(null, false, false, null);
      if (evt == null || WinBase.INVALID_HANDLE_VALUE.equals(evt)) {
        throw new IOException("CreateEvent failed: " + Kernel32.INSTANCE.GetLastError());
      }

      // see readOverlapped() on why only the raw pointer is passed to native calls
      WinBase.OVERLAPPED overlapped = newOverlapped(evt);
      Pointer ol = overlapped.getPointer();

      try {
        IntByReference bytesWritten = new IntByReference();
        // continue after what has already been written, a partial write must not resend the beginning
        boolean ok = ExtendedKernel32.INSTANCE.WriteFile(handle, nativeBuf.share(totalWritten), len - totalWritten, null, ol);
        if (!ok) {
          int err = Kernel32.INSTANCE.GetLastError();

          if (err != WinError.ERROR_IO_PENDING) {
            if (isPeerClosed(err)) {
              throw new IOException("writeOverlapped: pipe closed by peer (" + err + ")");
            }
            throw new IOException("WriteFile failed: " + err);
          }

          WaitResult wait = awaitEvent(evt, waitMillis);
          if (wait != WaitResult.SIGNALED) {
            // see the matching comment in readOverlapped: must drain via GetOverlappedResult(bWait=true)
            // before the native memory becomes eligible for GC.
            ExtendedKernel32.INSTANCE.CancelIoEx(handle, ol);
            IntByReference drained = new IntByReference();
            ExtendedKernel32.INSTANCE.GetOverlappedResult(handle, ol, drained, true);
            IOException failure = waitFailure(wait, "writeOverlapped", waitMillis);
            if (failure instanceof InterruptedIOException) {
              ((InterruptedIOException) failure).bytesTransferred = totalWritten + Math.max(0, drained.getValue());
            }
            log.debug("writeOverlapped gave up: {}; written={}/{}", wait, totalWritten + Math.max(0, drained.getValue()), len);
            throw failure;
          }
        }

        // The operation is done (synchronous WriteFile) or its event is signaled, so this doesn't block.
        if (!ExtendedKernel32.INSTANCE.GetOverlappedResult(handle, ol, bytesWritten, true)) {
          int err = Kernel32.INSTANCE.GetLastError();
          if (err == WinError.ERROR_OPERATION_ABORTED) {
            throw new IOException("writeOverlapped: operation aborted");
          }
          if (isPeerClosed(err)) {
            throw new IOException("writeOverlapped: pipe closed by peer (" + err + ")");
          }
          throw new IOException("GetOverlappedResult(write) failed: " + err);
        }

        int n = bytesWritten.getValue();
        if (n <= 0) {
          // possible when the peer has closed its end
          throw new IOException("writeOverlapped: wrote 0 bytes, likely peer closed");
        }

        totalWritten += n;
      }
      finally {
        closeHandle(evt);
        Reference.reachabilityFence(overlapped);
      }
    }
    Reference.reachabilityFence(nativeBuf);
  }

  private static WinBase.OVERLAPPED newOverlapped(WinNT.HANDLE evt) {
    WinBase.OVERLAPPED overlapped = new WinBase.OVERLAPPED();
    overlapped.hEvent = evt;
    overlapped.write(); // write the struct to native memory once, the kernel owns it from now on
    overlapped.setAutoSynch(false);
    return overlapped;
  }

  private static int copyRead(Memory nativeBuf, byte[] buf, int n) {
    nativeBuf.read(0, buf, 0, n);
    return n;
  }

  private enum WaitResult {
    SIGNALED, TIMED_OUT, INTERRUPTED, FAILED
  }

  /**
   * Upper bound for a single native wait, so that a pending operation notices {@link Thread#interrupt()}.
   * A native WaitForSingleObject call can't be interrupted from Java, but callers rely on interrupts to
   * cancel blocking reads, e.g. the docker-remote-api-client via kotlinx.coroutines' runInterruptible.
   */
  private static final int WAIT_SLICE_MS = 100;

  /**
   * Waits for the event to become signaled.
   *
   * @param timeoutMillis Java-style timeout, 0 waits indefinitely (WaitForSingleObject would treat 0 as "don't wait at all")
   */
  private static WaitResult awaitEvent(WinNT.HANDLE evt, int timeoutMillis) {
    final long deadline = timeoutMillis <= 0 ? Long.MAX_VALUE : System.nanoTime() + timeoutMillis * 1_000_000L;
    while (true) {
      if (Thread.currentThread().isInterrupted()) {
        return WaitResult.INTERRUPTED;
      }
      long sliceMs = WAIT_SLICE_MS;
      if (deadline != Long.MAX_VALUE) {
        long remainingMs = (deadline - System.nanoTime() + 999_999L) / 1_000_000L;
        if (remainingMs <= 0) {
          return WaitResult.TIMED_OUT;
        }
        sliceMs = Math.min(sliceMs, remainingMs);
      }
      int wait = Kernel32.INSTANCE.WaitForSingleObject(evt, (int) sliceMs);
      if (wait == WinBase.WAIT_OBJECT_0) {
        return WaitResult.SIGNALED;
      }
      if (wait != WinError.WAIT_TIMEOUT) {
        log.debug("WaitForSingleObject returned {}, last error={}", wait, Kernel32.INSTANCE.GetLastError());
        return WaitResult.FAILED;
      }
    }
  }

  private static IOException waitFailure(WaitResult wait, String operation, int timeoutMillis) {
    switch (wait) {
      case TIMED_OUT:
        return new SocketTimeoutException(operation + " timed out after " + timeoutMillis + "ms");
      case INTERRUPTED:
        // the thread's interrupt status stays set
        return new InterruptedIOException(operation + " interrupted");
      default:
        return new IOException(operation + " failed: WaitForSingleObject failed");
    }
  }

  private static boolean isPeerClosed(int err) {
    return err == WinError.ERROR_BROKEN_PIPE || err == WinError.ERROR_PIPE_NOT_CONNECTED || err == WinError.ERROR_NO_DATA;
  }

  public static boolean readToBuffer(HANDLE handle, byte[] buf, IntByReference bytesRead) {
    return Kernel32.INSTANCE.ReadFile(handle, buf, buf.length, bytesRead, null);
  }

  public static boolean writeFromBuffer(HANDLE handle, byte[] buf, int len, IntByReference written) {
    return Kernel32.INSTANCE.WriteFile(handle, buf, len, written, null);
  }

  public static void closeHandle(HANDLE handle) {
    if (handle != null && !INVALID_HANDLE_VALUE.equals(handle)) {
      Kernel32.INSTANCE.CloseHandle(handle);
    }
  }
}
