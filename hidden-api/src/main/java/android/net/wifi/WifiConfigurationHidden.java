package android.net.wifi;

import android.net.IpConfiguration;
import dev.rikka.tools.refine.RefineAs;

/**
 * 隐藏 API 存根：`WifiConfiguration` 的静态 IP 读写与 `addSecurityParams`。
 * `setIpConfiguration()` 到 API 33 才公开，Android 12 恢复静态 IP 与过渡模式写入经 Refine 落到真类。
 */
@RefineAs(WifiConfiguration.class)
public class WifiConfigurationHidden {

  public IpConfiguration getIpConfiguration() {
    throw new RuntimeException("Stub!");
  }

  public void setIpConfiguration(IpConfiguration ipConfiguration) {
    throw new RuntimeException("Stub!");
  }

  /** 参数是 securityType（非 keyMgmt 位值）；过渡模式逐个添加可避免退化成纯 WPA3。 */
  public void addSecurityParams(int securityType) {
    throw new RuntimeException("Stub!");
  }
}
