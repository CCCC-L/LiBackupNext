// IAppManagerService.aidl
package com.cc.libackupnext.service;


// Declare any non-default types here with import statements

interface IAppManagerService {

  List<UserInfo> getUsers();

  ParcelFileDescriptor getInstalledAppsAsUser(int userId);

  /**
   * 按需取单个应用图标（WEBP 字节）。用于主进程拿不到图标的情况：
   * 跨用户的应用、以及被 hide / 对普通应用不可见的包（例如 KernelSU 管理器）。
   */
  byte[] getIcon(String packageName, int userId);

  void forceStop(String packageName, int userId);

  /**
   * 暂停应用：优先冻结 uid 父级 cgroup（cgroup.freeze）并挂替身锁防外部解冻；
   * 内核不支持或共享 uid / 系统 uid 时降级为按包名精确匹配的 SIGSTOP。
   *
   * @return 是否成功建立暂停（cgroup 方式下即使应用当前没在跑也会预冻结防备份途中拉起）
   */
  boolean pauseApp(String packageName, int userId);

  /**
   * 取消暂停：先卸替身挂载再写 cgroup.freeze=0（或 SIGCONT），原地恢复。
   * @return 是否确认解除；false 时调用方保留恢复凭据以便重试
   */
  boolean resumeApp(String packageName, int userId);

  void freeze(String packageName, int userId);

  void unFreeze(String packageName, int userId);

  void clearAppData(String packageName, int userId);

  void unInstall(String packageName, int userId);

  /**
   * 批量判断目录是否存在。**传物理路径**（`/data/media/<userId>/…`）——
   * 主进程只看得见自己用户的空间，别的用户的目录只能由 root 判。
   *
   * @param request JSON：{paths:["/data/media/10/DCIM", ...]}
   * @return JSON：{ok:true, existing:[确实存在的那些]}
   */
  String statDirs(String request);

  /**
   * 打开 / 关闭 Wi-Fi。普通应用从 Android 10 起就没这个权限了，只能由 root 侧代劳。
   *
   * @return 成功返回空字符串；失败返回具体原因
   */
  String setWifiEnabled(boolean enabled);

  /**
   * 清理不在 [keepKeys]（元素为 `包名|userId`）里的全部孤儿 cgroup 冻结与替身挂载。
   * 用于进程被杀 / 崩溃后的收尾，避免正在进行的备份被误解冻。
   */
  void recoverOrphanFreezes(in List<String> keepKeys);
}
