/**
 * IR v1 对象模型。
 *
 * <p>项目是对象集合：外层固定 {@code irVersion/id/kind/parentId/orderKey}，路径、方法、目录和标题都可变，
 * 移动保留 ID，复制分配新 ID。对象间按 ID 引用，导出时才推导目标名称（docs/01 §2）。
 *
 * <p>本包保持纯 Java：只依赖 JDK 与 Jackson，禁止引用 Spring（由 verifyLayering 强制）。
 */
package io.specferry.core.model;
