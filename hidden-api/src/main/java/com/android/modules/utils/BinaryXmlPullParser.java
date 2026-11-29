package com.android.modules.utils;

import java.io.InputStream;

/**
 * AOSP 的 ABX（Android Binary XML）解析器 stub。
 *
 * 就是 `Xml.newBinaryPullParser()` 背后的实现类（`@hide`，public SDK 里没有）。
 * 不能给 `android.util.Xml` 加 stub —— 它是 public 类，android.jar 优先，同名 stub
 * 会被覆盖、编译期拿不到那个方法。只能直接 stub 这个类，运行期用系统那份。
 *
 * 只声明实际用到的方法，签名与 AOSP 保持一致。
 */
public class BinaryXmlPullParser {

  public BinaryXmlPullParser() {
    throw new RuntimeException("Stub!");
  }

  public void setInput(InputStream inputStream, String encoding) {
    throw new RuntimeException("Stub!");
  }

  public int getEventType() {
    throw new RuntimeException("Stub!");
  }

  public int next() {
    throw new RuntimeException("Stub!");
  }

  public String getName() {
    throw new RuntimeException("Stub!");
  }

  public int getAttributeCount() {
    throw new RuntimeException("Stub!");
  }

  public String getAttributeName(int index) {
    throw new RuntimeException("Stub!");
  }

  public String getAttributeValue(int index) {
    throw new RuntimeException("Stub!");
  }
}
