/**
 * 文件适配（docs/01 §3「Git 目录约定」、docs/01 §2「规范化」）。
 *
 * <p>{@link io.specferry.adapters.file.IrFileStore} 负责工作区目录布局下的规范 YAML 读写：
 * 目录布局（specferry.yaml、apis/、schemas/、environments/、examples/、tests/、docs/ 与
 * .specferry/local/）、文件名规则（对象内容派生 slug + ObjectId 前 8 位短 ID，跨 materialize 稳定，
 * 文件名与目录不参与身份）、安全 YAML 解析（SafeConstructor，拒绝重复键/自定义标签/越界别名，
 * docs/01 §2）与规范输出（扁平形态、键名字典序、两空格缩进、LF，docs/01 §3）。
 * 单文件写入原子：临时文件 + fsync + 同卷 ATOMIC_MOVE 替换（不支持时退 REPLACE_EXISTING），
 * Windows 占用失败保留原件并重试（docs/01 §3）。
 * {@link io.specferry.adapters.file.LocalBaselineStore} 以同样的原子写维护
 * {@code .specferry/local/baseline.json}（绑定游标基线，docs/01 §3）。
 *
 * <p>P0 边界：父 folder 缺失时目录链退化到 kind 根目录（无目录继承语义）；asset 不落地
 * （scan 跳过、materialize 忽略，按内容摘要存储由后续工单实现）；markdown 不拆独立文件
 * （document 正文随对象 YAML 落盘，descriptionFile 规范化由上层负责）；materialize 只写出
 * 给定集合、不清除未提及的既有文件（工作树级清理由调用方用 git 负责，docs/01 §5）；
 * 工作树级时序与互斥（检查状态、合并、锁）由上层同步引擎负责。
 *
 * <p>依赖：core:model（IR 对象与映射）+ SnakeYAML（docs/01 §2 安全 YAML 1.2 解析），
 * 见 adapters/file/build.gradle。
 */
package io.specferry.adapters.file;
