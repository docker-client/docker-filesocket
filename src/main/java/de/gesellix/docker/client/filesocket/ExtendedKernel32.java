package de.gesellix.docker.client.filesocket;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.W32APIOptions;

public interface ExtendedKernel32 extends Library {

  ExtendedKernel32 INSTANCE = Native.load("kernel32", ExtendedKernel32.class, W32APIOptions.DEFAULT_OPTIONS);

  boolean GetOverlappedResult(
      WinNT.HANDLE hFile,
      WinBase.OVERLAPPED lpOverlapped,
      IntByReference lpNumberOfBytesTransferred,
      boolean bWait
  );

  /**
   * Variant taking the raw OVERLAPPED pointer. Prefer this one for overlapped I/O: passing a
   * {@link WinBase.OVERLAPPED} Structure lets JNA auto-write its Java-side fields into native memory
   * before the call, overwriting the completion status set by the kernel.
   */
  boolean GetOverlappedResult(
      WinNT.HANDLE hFile,
      Pointer lpOverlapped,
      IntByReference lpNumberOfBytesTransferred,
      boolean bWait
  );

  /**
   * ReadFile with a native buffer and raw OVERLAPPED pointer, both of which must stay valid
   * until the (possibly asynchronous) operation has completed.
   */
  boolean ReadFile(
      WinNT.HANDLE hFile,
      Pointer lpBuffer,
      int nNumberOfBytesToRead,
      IntByReference lpNumberOfBytesRead,
      Pointer lpOverlapped
  );

  /**
   * WriteFile with a native buffer and raw OVERLAPPED pointer, both of which must stay valid
   * until the (possibly asynchronous) operation has completed.
   */
  boolean WriteFile(
      WinNT.HANDLE hFile,
      Pointer lpBuffer,
      int nNumberOfBytesToWrite,
      IntByReference lpNumberOfBytesWritten,
      Pointer lpOverlapped
  );

  /**
   * Cancels all pending I/O operations on the specified file handle.
   *
   * @param hFile        The handle to the file or I/O device.
   * @param lpOverlapped Reserved; should be NULL.
   * @return true if successful; false otherwise.
   */
  boolean CancelIoEx(
      WinNT.HANDLE hFile,
      Pointer lpOverlapped
  );
}
