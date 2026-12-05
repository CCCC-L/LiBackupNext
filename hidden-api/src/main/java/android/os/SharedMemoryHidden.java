package android.os;

import dev.rikka.tools.refine.RefineAs;

/**
 * 隐藏 API 存根：`SharedMemory.getFd()` 是 @hide（标了 @UnsupportedAppUsage）。
 *
 * `mmap` 要的是 fd 而不是 `MappedByteBuffer` —— 后者被回收时会 `munmap`，
 * 而这块内存的写入方是 Rust，撤销时机得由写的人决定。
 */
@RefineAs(SharedMemory.class)
public class SharedMemoryHidden {

  /** 共享内存底层的 fd。归 SharedMemory 所有，调用方只读不改、不要 close。 */
  public int getFd() {
    throw new RuntimeException("Stub!");
  }
}
