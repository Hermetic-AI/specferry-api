package io.specferry.apps.agent.sync;

import java.nio.file.Path;

/**
 * 同步引擎选项。
 *
 * @param dryRun 只做 plan 与合并预览，不向服务端提交、不改动本地文件与 Git
 */
public record EngineOptions(boolean dryRun) {

    public static EngineOptions normal() {
        return new EngineOptions(false);
    }

    public static EngineOptions preview() {
        return new EngineOptions(true);
    }
}
