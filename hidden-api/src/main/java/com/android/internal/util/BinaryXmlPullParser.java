package com.android.internal.util;

import java.io.InputStream;

/**
 * AOSP 的 ABX（Android Binary XML）解析器 stub。
 *
 * `@hide` 类，public SDK 里没有，但运行期系统里有；app 以 compileOnly 引用本模块，
 * 编译期只用到签名，运行期用的是系统那份。
 *
 * 用它而不是 {@code android.util.Xml.newBinaryPullParser()}：`android.util.Xml` 是
 * public 类，hidden-api 的同名 stub 会被 android.jar 覆盖（编译期就拿不到那个方法）。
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
