package de.gesellix.docker.client.filesocket;

import static com.sun.jna.platform.win32.WinBase.INVALID_HANDLE_VALUE;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinError;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.platform.win32.WinNT.HANDLE;
import com.sun.jna.ptr.IntByReference;

public final class NamedPipeUtils {

  private static final Logger log = LoggerFactory.getLogger(NamedPipeUtils.class);

  private NamedPipeUtils() {
  }

  /**
   * @param totalTimeoutMs   overall deadline for the connect attempt, e.g. 15000. 0 means wait indefinitely.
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
        // server hasn't created the pipe yet -> short, exponential backoff
        long sleepMs = remainingMs == Long.MAX_VALUE ? notFoundBackoff : Math.min(notFoundBackoff, remainingMs);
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
    WinNT.HANDLE evt = Kernel32.INSTANCE.CreateEvent(null, false, false, null);
    if (evt == null || WinBase.INVALID_HANDLE_VALUE.equals(evt)) {
      throw new IOException("CreateEvent failed: " + Kernel32.INSTANCE.GetLastError());
    }

    WinBase.OVERLAPPED overlapped = new WinBase.OVERLAPPED();
    overlapped.hEvent = evt;
    overlapped.write(); // write the struct to native memory

    try {
      IntByReference bytesRead = new IntByReference();
      boolean ok = Kernel32.INSTANCE.ReadFile(handle, buf, buf.length, null, overlapped);
      if (!ok) {
        int err = Kernel32.INSTANCE.GetLastError();
        if (err != WinError.ERROR_IO_PENDING) {
          if (err == WinError.ERROR_BROKEN_PIPE || err == WinError.ERROR_PIPE_NOT_CONNECTED || err == WinError.ERROR_NO_DATA) {
            return -1; // EOF: pipe closed by peer
          }
          throw new IOException("ReadFile failed: " + err);
        }

        int wait = Kernel32.INSTANCE.WaitForSingleObject(evt, timeoutMillis);
        if (wait != WinBase.WAIT_OBJECT_0) {
          // Give up waiting and cancel the still-pending read. CancelIoEx only *requests* cancellation --
          // the kernel may still be about to write into `overlapped`/signal `evt` after it returns. We must
          // block until that's truly settled (GetOverlappedResult with bWait=true) before this method
          // returns and evt/overlapped become eligible for cleanup/GC; otherwise the OS can end up writing
          // into freed native memory once the JNA-backed structures are gone, corrupting the heap. The
          // drain call's own result/error is irrelevant here, we only need it to have happened.
          ExtendedKernel32.INSTANCE.CancelIoEx(handle, overlapped.getPointer());
          ExtendedKernel32.INSTANCE.GetOverlappedResult(handle, overlapped, new IntByReference(), true);
          throw new SocketTimeoutException("Named pipe read timed out after " + timeoutMillis + "ms");
        }
      }

      // Pick up the result. bWait=true here: we already know the op is done (synchronous ReadFile) or its
      // event is signaled (async path above), so this never actually blocks -- but bWait=false raced with
      // the OS occasionally still settling the completion state right after a synchronous ReadFile, causing
      // spurious ERROR_IO_INCOMPLETE (996).
      if (!ExtendedKernel32.INSTANCE.GetOverlappedResult(handle, overlapped, bytesRead, true)) {
        int err = Kernel32.INSTANCE.GetLastError();
        if (err == WinError.ERROR_OPERATION_ABORTED) {
          return -1; // EOF: read was cancelled, e.g. via CancelIoEx() during close()
        }
        if (err == WinError.ERROR_BROKEN_PIPE || err == WinError.ERROR_PIPE_NOT_CONNECTED || err == WinError.ERROR_NO_DATA) {
          return -1; // EOF: pipe closed by peer
        }
        throw new IOException("GetOverlappedResult(read) failed: " + err);
      }

      int n = bytesRead.getValue();
      log.debug("Bytes read: {}", n);
      return n == 0 ? -1 : n; // 0 bytes on a message-mode pipe read signals EOF
    }
    finally {
      closeHandle(evt);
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

    int totalWritten = 0;

    while (totalWritten < len) {
      long remainingMs = deadline == Long.MAX_VALUE ? Integer.MAX_VALUE : (deadline - System.nanoTime()) / 1_000_000L;
      if (remainingMs <= 0) {
        throw new SocketTimeoutException("writeOverlapped: overall timeout after " + timeoutMs + "ms; written=" + totalWritten + "/" + len);
      }

      WinNT.HANDLE evt = Kernel32.INSTANCE.CreateEvent(null, false, false, null);
      if (evt == null || WinBase.INVALID_HANDLE_VALUE.equals(evt)) {
        throw new IOException("CreateEvent failed: " + Kernel32.INSTANCE.GetLastError());
      }

      WinBase.OVERLAPPED ol = new WinBase.OVERLAPPED();
      ol.hEvent = evt;
      ol.write();

      try {
        IntByReference bytesWritten = new IntByReference();
        boolean ok = Kernel32.INSTANCE.WriteFile(handle, buf, len, null, ol);
        if (!ok) {
          int err = Kernel32.INSTANCE.GetLastError();

          if (err != WinError.ERROR_IO_PENDING) {
            if (err == WinError.ERROR_NO_DATA || err == WinError.ERROR_BROKEN_PIPE) {
              throw new IOException("writeOverlapped: pipe closed by peer");
            }
            throw new IOException("WriteFile failed: " + err);
          }

          int wait = Kernel32.INSTANCE.WaitForSingleObject(evt, (int) Math.min(Integer.MAX_VALUE, remainingMs));
          if (wait != WinBase.WAIT_OBJECT_0) {
            // see the matching comment in readOverlapped: must drain via GetOverlappedResult(bWait=true)
            // before returning, or the kernel can still write into ol/evt after they're freed/GC'd.
            ExtendedKernel32.INSTANCE.CancelIoEx(handle, ol.getPointer());
            ExtendedKernel32.INSTANCE.GetOverlappedResult(handle, ol, new IntByReference(), true);
            throw new SocketTimeoutException("writeOverlapped: wait timed out (wait=" + wait + ")");
          }
        }

        // bWait=true: same rationale as in readOverlapped -- avoids racing a synchronous WriteFile
        // completion, which could otherwise surface a spurious ERROR_IO_INCOMPLETE (996).
        if (!ExtendedKernel32.INSTANCE.GetOverlappedResult(handle, ol, bytesWritten, true)) {
          int err = Kernel32.INSTANCE.GetLastError();
          if (err == WinError.ERROR_OPERATION_ABORTED) {
            throw new IOException("writeOverlapped: operation aborted");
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
      }
    }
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
