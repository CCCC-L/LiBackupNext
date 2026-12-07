package android.content.pm;

import android.graphics.drawable.Drawable;
import android.os.UserHandle;
import dev.rikka.tools.refine.RefineAs;
import java.util.List;

@RefineAs(PackageManager.class)
public class PackageManagerHidden {

  public List<PackageInfo> getInstalledPackagesAsUser(int flags, int userId) {
    throw new RuntimeException("Stub!");
  }

  public PackageInfo getPackageInfoAsUser(String packageName, int flags, int userId) {
    throw new RuntimeException("Stub!");
  }

  public Drawable getApplicationIcon(ApplicationInfo info) {
    throw new RuntimeException("Stub!");
  }

  /** 卸载指定用户下的应用。 */
  public void deletePackageAsUser(String packageName, IPackageDeleteObserver observer, int flags,
      int userId) {
    throw new RuntimeException("Stub!");
  }

  /** 授予运行时权限。需要 GRANT_RUNTIME_PERMISSIONS。 */
  public void grantRuntimePermission(String packageName, String permissionName, UserHandle user) {
    throw new RuntimeException("Stub!");
  }

  /** 撤销运行时权限。需要 REVOKE_RUNTIME_PERMISSIONS。 */
  public void revokeRuntimePermission(String packageName, String permissionName, UserHandle user,
      String reason) {
    throw new RuntimeException("Stub!");
  }
}
