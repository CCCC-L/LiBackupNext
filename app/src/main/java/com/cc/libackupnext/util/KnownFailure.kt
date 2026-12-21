package com.cc.libackupnext.util

/**
 * 已归类的失败：message 已经是给用户看的结论，调用栈是固定路径、没有定位价值。
 *
 * 日志里遇到实现了它的异常只写一行 message，不再附栈；未归类的异常（NPE 等）
 * 照常带栈。避免同一次断连在三层各打一份栈把日志撑满。
 */
interface KnownFailure
