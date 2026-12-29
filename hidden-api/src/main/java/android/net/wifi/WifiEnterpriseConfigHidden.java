package android.net.wifi;

import dev.rikka.tools.refine.RefineAs;

/**
 * 隐藏 API 存根：`WifiEnterpriseConfig` 的 CA 证书别名与 `caPath` 读写接口。
 *
 * Android 12+ 框架会把内联 CA 证书转存 keystore 并在 `ca_cert` 字段里记别名，
 * 读回来时 `getCaCertificates()` 为空，需要靠别名重绑（或配合内联证书跨机导入）。
 * 别名 getter 剥掉 `keystore://CACERT_` 前缀，对应 setter 自动补回前缀，两者互逆。
 */
@RefineAs(WifiEnterpriseConfig.class)
public class WifiEnterpriseConfigHidden {

  public String getCaCertificateAlias() {
    throw new RuntimeException("Stub!");
  }

  public void setCaCertificateAlias(String alias) {
    throw new RuntimeException("Stub!");
  }

  public String[] getCaCertificateAliases() {
    throw new RuntimeException("Stub!");
  }

  public void setCaCertificateAliases(String[] aliases) {
    throw new RuntimeException("Stub!");
  }

  public String getCaPath() {
    throw new RuntimeException("Stub!");
  }

  public void setCaPath(String path) {
    throw new RuntimeException("Stub!");
  }
}
