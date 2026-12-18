package io.specferry.tooling.formats;

/**
 * cURL 命令所属的 shell 方言（docs/03 §3.1：按 shell 方言独立分词、分开做转义）。
 *
 * <p>两种方言的词法与转义规则互不通用：POSIX 依靠单引号、双引号与反斜杠；
 * PowerShell 依靠单引号、双引号与反引号。{@link CurlCodec#parse} 与
 * {@link CurlCodec#render} 都必须显式指定方言，绝不做跨方言猜测。
 */
public enum CurlDialect {

    /** POSIX shell（bash/zsh 等）：单引号字面、双引号有限转义、行尾反斜杠续行。 */
    POSIX("curl"),

    /** PowerShell（Windows，调用 curl.exe 的形态）：单引号字面（'' 转义）、双引号反引号转义、行尾反引号续行。 */
    POWERSHELL("curl.exe");

    private final String programName;

    CurlDialect(String programName) {
        this.programName = programName;
    }

    /** 该方言下渲染使用的命令程序名。 */
    public String programName() {
        return programName;
    }
}
