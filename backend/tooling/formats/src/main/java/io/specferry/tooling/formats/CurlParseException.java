package io.specferry.tooling.formats;

/**
 * 源文本无法按指定 shell 方言解析为 cURL 命令（docs/03 §3 的 validate 语义：阻断导入的结构性错误）。
 *
 * <p>覆盖：不以 curl / curl.exe 开头、引号或反引号未闭合、行尾转义缺少字符、
 * 缺少请求 URL、{@code -H} 取值缺少冒号分隔、无法识别的 HTTP 方法等。继承
 * {@link IllegalArgumentException}，便于调用方按统一的参数异常处理。
 *
 * <p>与 {@link ImportLoss} 的区别：损失是「可导入但有降级」（如未知选项按阻断级损失上报、
 * 命令仍可解析），本异常是「不可导入」。异常消息始终附带出错位置与原文片段摘要，便于定位。
 */
public class CurlParseException extends IllegalArgumentException {

    /** 摘要窗口：出错位置之前保留的字符数。 */
    private static final int EXCERPT_BEFORE = 20;

    /** 摘要窗口：出错位置之后保留的字符数。 */
    private static final int EXCERPT_AFTER = 30;

    /** 摘要窗口：无法定位时的整体截断长度。 */
    private static final int EXCERPT_WINDOW = 40;

    /** 出错位置（commandText 中的字符下标）；整体性错误（无法定位到具体字符）为 -1。 */
    private final int position;

    public CurlParseException(String commandText, int position, String message) {
        super("无法解析 cURL 命令（位置 " + position + "）: " + message + "；原文片段: " + excerptOf(commandText, position));
        this.position = position;
    }

    /** 出错位置（commandText 中的字符下标），整体性错误为 -1。 */
    public int position() {
        return position;
    }

    /** 位置附近的原文摘要：前后各取若干字符，换行压为空格，截断处加省略号。 */
    private static String excerptOf(String commandText, int position) {
        if (commandText == null || commandText.isEmpty()) {
            return "";
        }
        int from = position < 0 ? 0 : Math.max(0, position - EXCERPT_BEFORE);
        int to = position < 0
                ? Math.min(commandText.length(), EXCERPT_WINDOW)
                : Math.min(commandText.length(), position + EXCERPT_AFTER);
        String snippet = commandText.substring(from, to).replaceAll("\r\n|\n|\r", " ");
        return (from > 0 ? "…" : "") + snippet + (to < commandText.length() ? "…" : "");
    }
}
