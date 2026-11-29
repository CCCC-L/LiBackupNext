package com.android.modules.utils;

import java.io.OutputStream;
import org.xmlpull.v1.XmlSerializer;

/**
 * AOSP 的 ABX（Android Binary XML）序列化器 stub。
 *
 * 就是 `Xml.newBinarySerializer()` 背后的实现类（`@hide`，public SDK 里没有）。
 * 用它生成 ABX，不需要 `xml2abx` 命令，也不往系统目录写文本临时文件。
 *
 * 所有签名都按 Android 13/15 真机反射结果写死，**不能按 `XmlSerializer` 接口猜**：
 * - `startDocument` 是 `(String, Boolean)` 装箱签名，接口里是 `(String, boolean)`；
 * - `startTag` / `endTag` / `attribute` 返回 `XmlSerializer`，接口里也是，但 stub 若写 `void`
 *   会生成 `(...)V` 描述符，与系统的 `(...)Lorg/xmlpull/v1/XmlSerializer;` 不符 ——
 *   JVM 方法描述符含返回类型，运行时逐个抛 `NoSuchMethodError`。
 */
public class BinaryXmlSerializer {

  public BinaryXmlSerializer() {
    throw new RuntimeException("Stub!");
  }

  public void setOutput(OutputStream os, String encoding) {
    throw new RuntimeException("Stub!");
  }

  public void startDocument(String encoding, Boolean standalone) {
    throw new RuntimeException("Stub!");
  }

  public XmlSerializer startTag(String namespace, String name) {
    throw new RuntimeException("Stub!");
  }

  public XmlSerializer attribute(String namespace, String name, String value) {
    throw new RuntimeException("Stub!");
  }

  public XmlSerializer endTag(String namespace, String name) {
    throw new RuntimeException("Stub!");
  }

  public void endDocument() {
    throw new RuntimeException("Stub!");
  }

  public void flush() {
    throw new RuntimeException("Stub!");
  }
}
