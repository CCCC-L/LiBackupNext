package com.android.internal.util;

import java.io.OutputStream;

/**
 * AOSP 的 ABX（Android Binary XML）序列化器 stub。
 *
 * 和 {@link BinaryXmlPullParser} 一对：`@hide` 类，public SDK 里没有，运行期系统里有。
 * app 以 compileOnly 引用本模块，编译期只用签名。
 *
 * 用它生成 ABX，就不需要 `xml2abx` 命令，也不用往系统目录写文本临时文件。
 * 只声明实际用到的方法，签名与 AOSP 保持一致。
 */
public class BinaryXmlSerializer {

  public BinaryXmlSerializer() {
    throw new RuntimeException("Stub!");
  }

  public void setOutput(OutputStream os, String encoding) {
    throw new RuntimeException("Stub!");
  }

  public void startDocument(String encoding, boolean standalone) {
    throw new RuntimeException("Stub!");
  }

  public void startTag(String namespace, String name) {
    throw new RuntimeException("Stub!");
  }

  public void attribute(String namespace, String name, String value) {
    throw new RuntimeException("Stub!");
  }

  public void endTag(String namespace, String name) {
    throw new RuntimeException("Stub!");
  }

  public void endDocument() {
    throw new RuntimeException("Stub!");
  }

  public void flush() {
    throw new RuntimeException("Stub!");
  }
}
