package io.specferry.tooling.formats;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * cURL 双向转换的 P0 契约测试：方言分词、flag 语义、损失清单、转义正确性与确定性往返。
 *
 * <p>覆盖 docs/03 §3.1「cURL · P0」行：常用引号、-X、-H、-d、-F、-G、--url 与重复参数；
 * POSIX 与 PowerShell 两方言独立分词；绝不执行命令、绝不读取 @file；密钥占位；未知选项阻断。
 */
class CurlCodecTest {

    private static final String ORDERS_URL = "https://api.example.com/orders";

    private static final String SEARCH_URL = ORDERS_URL + "/search";

    @Nested
    class Tokenizer {

        @Test
        void posixHandlesSingleDoubleQuotesAndEscapes() {
            assertThat(ShellTokenizer.tokenize("curl -d 'a b' \"c\\\"d\" e", CurlDialect.POSIX))
                    .containsExactly("curl", "-d", "a b", "c\"d", "e");
            // 单引号内部的单引号按 '\'' 关闭-转义-重开惯例拼接
            assertThat(ShellTokenizer.tokenize("curl 'a'\\''b'", CurlDialect.POSIX))
                    .containsExactly("curl", "a'b");
            // 空引号产出空词元
            assertThat(ShellTokenizer.tokenize("curl ''", CurlDialect.POSIX))
                    .containsExactly("curl", "");
        }

        @Test
        void posixKeepsBackslashNAndDollarVerbatimInDoubleQuotes() {
            // \n 保持两字符原样传递（docs/03 §3.1 --data 语义）；$ 不展开（插值属上层）
            assertThat(ShellTokenizer.tokenize("curl -d \"a\\nb\" -d \"x$y\"", CurlDialect.POSIX))
                    .containsExactly("curl", "-d", "a\\nb", "-d", "x$y");
        }

        @Test
        void posixLineContinuationAndBackslashEscape() {
            assertThat(ShellTokenizer.tokenize("curl -d 'x' \\\n  -H 'A: b'", CurlDialect.POSIX))
                    .containsExactly("curl", "-d", "x", "-H", "A: b");
            // 续行前后词元直接相接（无空白插入，POSIX 语义）
            assertThat(ShellTokenizer.tokenize("a\\\nb", CurlDialect.POSIX))
                    .containsExactly("ab");
            // 引号外反斜杠转义任意字符（含空格与引号）
            assertThat(ShellTokenizer.tokenize("curl -d a\\ b", CurlDialect.POSIX))
                    .containsExactly("curl", "-d", "a b");
        }

        @Test
        void powerShellHandlesQuotesAndBacktickEscapes() {
            // 单引号字面，'' 转义为单引号
            assertThat(ShellTokenizer.tokenize("curl.exe -d 'a''b'", CurlDialect.POWERSHELL))
                    .containsExactly("curl.exe", "-d", "a'b");
            // 常见形态：-d "a=`"b`""
            assertThat(ShellTokenizer.tokenize("curl.exe -d \"a=`\"b`\"\"", CurlDialect.POWERSHELL))
                    .containsExactly("curl.exe", "-d", "a=\"b\"");
            // `$ 转义后保留字面 $
            assertThat(ShellTokenizer.tokenize("curl.exe -d \"p`$w\"", CurlDialect.POWERSHELL))
                    .containsExactly("curl.exe", "-d", "p$w");
            // `n 是真实换行（PowerShell 语义）
            assertThat(ShellTokenizer.tokenize("curl.exe -d \"x`ny\"", CurlDialect.POWERSHELL))
                    .containsExactly("curl.exe", "-d", "x\ny");
        }

        @Test
        void powerShellLineContinuationWithBacktick() {
            assertThat(ShellTokenizer.tokenize("curl.exe `\n  --url 'https://x'", CurlDialect.POWERSHELL))
                    .containsExactly("curl.exe", "--url", "https://x");
        }

        @Test
        void mixedWhitespaceSplitsTokens() {
            assertThat(ShellTokenizer.tokenize("  curl   -d \t 'x'  \r\n " + ORDERS_URL + "  ", CurlDialect.POSIX))
                    .containsExactly("curl", "-d", "x", ORDERS_URL);
        }

        @Test
        void rejectsUnterminatedQuotesWithPositionAndExcerpt() {
            assertThatThrownBy(() -> ShellTokenizer.tokenize("curl -d 'abc", CurlDialect.POSIX))
                    .isInstanceOfSatisfying(CurlParseException.class,
                            e -> assertThat(e.position()).isGreaterThan(0));
            assertThatThrownBy(() -> ShellTokenizer.tokenize("curl.exe -d \"abc", CurlDialect.POWERSHELL))
                    .isInstanceOf(CurlParseException.class)
                    .hasMessageContaining("位置")
                    .hasMessageContaining("curl.exe -d \"abc");
        }
    }

    @Nested
    class ParseFlags {

        @Test
        void bareUrlOnlyInfersGetWithNoLosses() {
            CurlCommand command = CurlCodec.parse("curl " + ORDERS_URL, CurlDialect.POSIX);

            assertThat(command.method()).isEqualTo("GET");
            assertThat(command.url()).isEqualTo(ORDERS_URL);
            assertThat(command.headers()).isEmpty();
            assertThat(command.query()).isEmpty();
            assertThat(command.body()).isNull();
            assertThat(command.formFields()).isEmpty();
            assertThat(command.losses()).isEmpty();
            assertThat(command.isPlainGet()).isTrue();
        }

        @Test
        void explicitMethodAndRepeatedHeadersKeepDuplicatesInOrder() {
            CurlCommand command = CurlCodec.parse(
                    "curl -X PUT --url " + ORDERS_URL + "/1 "
                            + "-H 'Content-Type: application/json' -H 'X-Trace: t1' -H 'X-Trace: t2' -H 'X-Empty;'",
                    CurlDialect.POSIX);

            assertThat(command.method()).isEqualTo("PUT");
            assertThat(command.headers()).containsExactly(
                    new Header("Content-Type", "application/json"),
                    new Header("X-Trace", "t1"),
                    new Header("X-Trace", "t2"),
                    new Header("X-Empty", ""));
        }

        @Test
        void attachedAndEqualsFormsOfFlags() {
            assertThat(CurlCodec.parse("curl -XPOST " + ORDERS_URL, CurlDialect.POSIX).method()).isEqualTo("POST");
            assertThat(CurlCodec.parse("curl --request=DELETE " + ORDERS_URL, CurlDialect.POSIX).method()).isEqualTo("DELETE");
            assertThat(CurlCodec.parse("curl --data-raw=abc " + ORDERS_URL, CurlDialect.POSIX).body()).isEqualTo("abc");
            assertThat(CurlCodec.parse("curl -H'X-A: 1' " + ORDERS_URL, CurlDialect.POSIX).headers())
                    .containsExactly(new Header("X-A", "1"));
        }

        @Test
        void multipleDataChunksConcatenateInOrderWithWarning() {
            CurlCommand command = CurlCodec.parse("curl -d 'a' -d 'b' -d 'c' " + ORDERS_URL, CurlDialect.POSIX);

            assertThat(command.method()).isEqualTo("POST");
            assertThat(command.body()).isEqualTo("abc");
            assertThat(command.losses()).hasSize(1);
            assertThat(command.losses().get(0).severity()).isEqualTo(ImportLoss.SEVERITY_WARNING);
            assertThat(command.losses().get(0).reason()).isEqualTo(CurlCodec.REASON_DATA_CONCATENATED);
            assertThat(command.losses().get(0).pointer()).isEqualTo(CurlCodec.POINTER_BODY);
        }

        @Test
        void getFlagMovesDataIntoQueryWithoutBody() {
            CurlCommand command = CurlCodec.parse("curl -G -d 'a=1' -d 'b=2' --url " + SEARCH_URL, CurlDialect.POSIX);

            assertThat(command.method()).isEqualTo("GET");
            assertThat(command.query()).containsExactly(new NameValuePair("a", "1"), new NameValuePair("b", "2"));
            assertThat(command.body()).isNull();
            assertThat(command.losses()).isEmpty();
        }

        @Test
        void methodInferenceThreeStates() {
            assertThat(CurlCodec.parse("curl " + ORDERS_URL, CurlDialect.POSIX).method()).isEqualTo("GET");
            assertThat(CurlCodec.parse("curl -d 'x' " + ORDERS_URL, CurlDialect.POSIX).method()).isEqualTo("POST");
            assertThat(CurlCodec.parse("curl -F 'a=1' " + ORDERS_URL, CurlDialect.POSIX).method()).isEqualTo("POST");
        }

        @Test
        void formFieldsKeepLiteralFileReferenceAndBlock() {
            CurlCommand command = CurlCodec.parse(
                    "curl -F 'name=张三' -F 'file=@./report.csv' " + ORDERS_URL + "/upload", CurlDialect.POSIX);

            assertThat(command.method()).isEqualTo("POST");
            assertThat(command.formFields()).containsExactly(
                    new NameValuePair("name", "张三"),
                    new NameValuePair("file", "@./report.csv"));
            assertThat(command.body()).isNull();
            // multipart 记 FILE_UPLOAD_UNSUPPORTED，@file 引用再记 FILE_READ_REJECTED，全部阻断级
            assertThat(command.losses()).allSatisfy(loss ->
                    assertThat(loss.severity()).isEqualTo(ImportLoss.SEVERITY_BLOCKED));
            assertThat(command.losses()).extracting(ImportLoss::reason)
                    .contains(CurlCodec.REASON_FILE_UPLOAD_UNSUPPORTED, CurlCodec.REASON_FILE_READ_REJECTED);
            assertThat(command.losses()).anySatisfy(loss -> {
                assertThat(loss.reason()).isEqualTo(CurlCodec.REASON_FILE_READ_REJECTED);
                assertThat(loss.pointer()).isEqualTo(CurlCodec.POINTER_FORM + "/file");
            });
        }

        @Test
        void dataFileReferenceIsRejectedNotRead() {
            CurlCommand command = CurlCodec.parse("curl -d @payload.json " + ORDERS_URL, CurlDialect.POSIX);

            assertThat(command.body()).isEqualTo("@payload.json");
            assertThat(command.method()).isEqualTo("POST");
            assertThat(command.losses()).hasSize(1);
            assertThat(command.losses().get(0).severity()).isEqualTo(ImportLoss.SEVERITY_BLOCKED);
            assertThat(command.losses().get(0).reason()).isEqualTo(CurlCodec.REASON_FILE_READ_REJECTED);
            assertThat(command.losses().get(0).pointer()).isEqualTo(CurlCodec.POINTER_BODY);
            assertThat(command.losses().get(0).fallback()).contains("@payload.json");
        }

        @Test
        void userCredentialsAreReplacedByPlaceholder() {
            CurlCommand command = CurlCodec.parse("curl -u alice:s3cret " + ORDERS_URL, CurlDialect.POSIX);

            assertThat(command.headers()).containsExactly(
                    new Header("Authorization", "Basic " + CurlCodec.PLACEHOLDER_BASIC_CREDENTIALS));
            assertThat(command.losses()).hasSize(1);
            assertThat(command.losses().get(0).severity()).isEqualTo(ImportLoss.SEVERITY_WARNING);
            assertThat(command.losses().get(0).reason()).isEqualTo(CurlCodec.REASON_BASIC_AUTH_REDACTED);
            assertThat(command.losses().get(0).pointer()).isEqualTo(CurlCodec.POINTER_AUTHORIZATION);
            // 密码不出现在结果的任何字段（含 record toString 展开后的全部内容）
            String dump = command.toString() + command.losses() + command.headers();
            assertThat(dump).doesNotContain("s3cret");
        }

        @Test
        void unknownOptionBlocksAndCarriesOptionName() {
            CurlCommand longOption = CurlCodec.parse("curl --compressed " + ORDERS_URL, CurlDialect.POSIX);

            assertThat(longOption.url()).isEqualTo(ORDERS_URL);
            assertThat(longOption.losses()).hasSize(1);
            assertThat(longOption.losses().get(0).severity()).isEqualTo(ImportLoss.SEVERITY_BLOCKED);
            assertThat(longOption.losses().get(0).reason()).isEqualTo(CurlCodec.REASON_UNKNOWN_OPTION);
            assertThat(longOption.losses().get(0).fallback()).contains("--compressed");

            CurlCommand shortOption = CurlCodec.parse("curl -L " + ORDERS_URL, CurlDialect.POSIX);
            assertThat(shortOption.losses().get(0).fallback()).contains("-L");
        }

        @Test
        void multipleUrlsKeepLastAndReportBlocked() {
            CurlCommand command = CurlCodec.parse("curl " + ORDERS_URL + " " + SEARCH_URL, CurlDialect.POSIX);

            assertThat(command.url()).isEqualTo(SEARCH_URL);
            assertThat(command.losses()).anySatisfy(loss -> {
                assertThat(loss.severity()).isEqualTo(ImportLoss.SEVERITY_BLOCKED);
                assertThat(loss.reason()).isEqualTo(CurlCodec.REASON_MULTI_URL_UNSUPPORTED);
            });
        }

        @Test
        void urlTemplateAndEmbeddedQueryAreKeptVerbatim() {
            String url = "https://{{baseUrl}}/orders?size=10&page=1";
            CurlCommand command = CurlCodec.parse("curl --url '" + url + "'", CurlDialect.POSIX);

            assertThat(command.url()).isEqualTo(url);
            // URL 自带的 query 串保留在 url 内原样不动，不拆入 query 列表
            assertThat(command.query()).isEmpty();
        }

        @Test
        void rejectsNonCurlMissingUrlAndMalformedHeader() {
            assertThatThrownBy(() -> CurlCodec.parse("wget " + ORDERS_URL, CurlDialect.POSIX))
                    .isInstanceOf(CurlParseException.class)
                    .hasMessageContaining("curl");
            assertThatThrownBy(() -> CurlCodec.parse("curl -X POST", CurlDialect.POSIX))
                    .isInstanceOf(CurlParseException.class)
                    .hasMessageContaining("URL");
            assertThatThrownBy(() -> CurlCodec.parse("curl -H 'BrokenHeader' " + ORDERS_URL, CurlDialect.POSIX))
                    .isInstanceOf(CurlParseException.class)
                    .hasMessageContaining("':'");
            assertThatThrownBy(() -> CurlCodec.parse("   ", CurlDialect.POSIX))
                    .isInstanceOf(CurlParseException.class);
            // 原文片段摘要携带出错位置
            assertThatThrownBy(() -> CurlCodec.parse("curl 'unclosed", CurlDialect.POSIX))
                    .isInstanceOfSatisfying(CurlParseException.class,
                            e -> assertThat(e.position()).isGreaterThan(0));
        }
    }

    @Nested
    class Render {

        @Test
        void plainGetOmitsMethodFlag() {
            CurlCommand get = CurlCodec.parse("curl " + ORDERS_URL, CurlDialect.POSIX);
            assertThat(CurlCodec.render(get, CurlDialect.POSIX)).isEqualTo("curl --url " + ORDERS_URL);

            CurlCommand post = CurlCodec.parse("curl -d 'x' " + ORDERS_URL, CurlDialect.POSIX);
            assertThat(CurlCodec.render(post, CurlDialect.POSIX)).contains("-X POST");
        }

        @Test
        void posixEscapesQuotesDollarsAndSpaces() {
            CurlCommand command = new CurlCommand("GET", ORDERS_URL,
                    List.of(new Header("X-Demo", "a'b$c d")), List.of(), null, List.of(), List.of());

            String text = CurlCodec.render(command, CurlDialect.POSIX);

            assertThat(text).contains("-H 'X-Demo: a'\\''b$c d'");
            assertThat(CurlCodec.parse(text, CurlDialect.POSIX).headers())
                    .containsExactly(new Header("X-Demo", "a'b$c d"));
        }

        @Test
        void powerShellEscapesQuotesDollarsAndBackticks() {
            CurlCommand command = new CurlCommand("POST", ORDERS_URL,
                    List.of(), List.of(), "a\"b`c$d", List.of(), List.of());

            String text = CurlCodec.render(command, CurlDialect.POWERSHELL);

            assertThat(text).contains("-d \"a`\"b``c`$d\"");
            assertThat(CurlCodec.parse(text, CurlDialect.POWERSHELL).body()).isEqualTo("a\"b`c$d");
        }

        @Test
        void multilineBodyIsPreservedVerbatim() {
            CurlCommand command = new CurlCommand("POST", ORDERS_URL,
                    List.of(), List.of(), "第一行\n第二行", List.of(), List.of());

            String posix = CurlCodec.render(command, CurlDialect.POSIX);
            assertThat(posix).contains("-d '第一行\n第二行'");
            assertThat(CurlCodec.parse(posix, CurlDialect.POSIX).body()).isEqualTo("第一行\n第二行");

            String powershell = CurlCodec.render(command, CurlDialect.POWERSHELL);
            assertThat(powershell).contains("-d \"第一行\n第二行\"");
            assertThat(CurlCodec.parse(powershell, CurlDialect.POWERSHELL).body()).isEqualTo("第一行\n第二行");
        }

        @Test
        void longCommandBreaksLinesWithDialectContinuation() {
            CurlCommand command = new CurlCommand("POST", "https://api.example.com/v1/orders/search?deep=true",
                    List.of(
                            new Header("Authorization", "Bearer {{token}}"),
                            new Header("X-Machine", "curl-codec-roundtrip-check"),
                            new Header("X-Another", "pad-pad-pad-pad-pad-pad-pad")),
                    List.of(), "{\"query\":\"张三\",\"limit\":10}", List.of(), List.of());

            String posix = CurlCodec.render(command, CurlDialect.POSIX);
            assertThat(posix).startsWith("curl \\");
            assertThat(posix).contains(" \\\n  ");
            assertThat(CurlCodec.parse(posix, CurlDialect.POSIX)).isEqualTo(command);

            String powershell = CurlCodec.render(command, CurlDialect.POWERSHELL);
            assertThat(powershell).startsWith("curl.exe `");
            assertThat(powershell).contains(" `\n  ");
            assertThat(CurlCodec.parse(powershell, CurlDialect.POWERSHELL)).isEqualTo(command);
        }

        @Test
        void queryIsRenderedWithGetFlagAndReparseable() {
            CurlCommand command = CurlCodec.parse("curl -G -d 'a=1' -d 'b=2' " + SEARCH_URL, CurlDialect.POSIX);

            String text = CurlCodec.render(command, CurlDialect.POSIX);

            assertThat(text).contains("-G");
            assertThat(text).contains("-d 'a=1'");
            assertThat(text).contains("-d 'b=2'");
            assertThat(text).doesNotContain("-X");
            assertThat(CurlCodec.parse(text, CurlDialect.POSIX)).isEqualTo(command);
        }
    }

    @Nested
    class RoundTrip {

        @Test
        void posixComplexCommandRoundTrips() {
            String source = "curl -X POST 'https://api.example.com/orders?src=curl' \\\n"
                    + "  -H 'Content-Type: application/json' \\\n"
                    + "  -H 'X-Trace: t1' \\\n"
                    + "  -H 'X-Trace: t2' \\\n"
                    + "  -d '{\"name\":\"张三\",\"note\":\"第1行\\n第2行\",\"q\":\"a\\\"b\"}'";

            CurlCommand command = CurlCodec.parse(source, CurlDialect.POSIX);
            assertThat(command.method()).isEqualTo("POST");
            assertThat(command.body())
                    .isEqualTo("{\"name\":\"张三\",\"note\":\"第1行\\n第2行\",\"q\":\"a\\\"b\"}");
            assertThat(command.losses()).isEmpty();

            String rendered = CurlCodec.render(command, CurlDialect.POSIX);
            CurlCommand reparsed = CurlCodec.parse(rendered, CurlDialect.POSIX);
            assertThat(reparsed).isEqualTo(command);
            // 可表达字段往返不允许新增损失
            assertThat(reparsed.losses()).isEmpty();
        }

        @Test
        void powerShellComplexCommandRoundTrips() {
            String source = "curl.exe -X POST \"https://api.example.com/orders\" `\n"
                    + "  -H \"Content-Type: application/json\" `\n"
                    + "  -H \"X-Trace: `\"t1`\"\" `\n"
                    + "  -d \"{`\"name`\":`\"张三`\",`\"price`\":12.5}\"";

            CurlCommand command = CurlCodec.parse(source, CurlDialect.POWERSHELL);
            assertThat(command.method()).isEqualTo("POST");
            assertThat(command.headers()).containsExactly(
                    new Header("Content-Type", "application/json"),
                    new Header("X-Trace", "\"t1\""));
            assertThat(command.body()).isEqualTo("{\"name\":\"张三\",\"price\":12.5}");
            assertThat(command.losses()).isEmpty();

            String rendered = CurlCodec.render(command, CurlDialect.POWERSHELL);
            CurlCommand reparsed = CurlCodec.parse(rendered, CurlDialect.POWERSHELL);
            assertThat(reparsed).isEqualTo(command);
            assertThat(reparsed.losses()).isEmpty();
        }

        @Test
        void renderIsByteDeterministicAndIdempotent() {
            CurlCommand command = CurlCodec.parse(
                    "curl -X PUT --url '" + ORDERS_URL + "/9' -H 'X-A: 1' -H 'X-A: 2' -d '{\"k\":\"值\"}'",
                    CurlDialect.POSIX);

            // 两次 render 逐字节相等（两方言各一套）
            assertThat(CurlCodec.render(command, CurlDialect.POSIX))
                    .isEqualTo(CurlCodec.render(command, CurlDialect.POSIX));
            assertThat(CurlCodec.render(command, CurlDialect.POWERSHELL))
                    .isEqualTo(CurlCodec.render(command, CurlDialect.POWERSHELL));

            // render → parse → render 幂等（canonical 形态）
            String once = CurlCodec.render(command, CurlDialect.POSIX);
            assertThat(CurlCodec.render(CurlCodec.parse(once, CurlDialect.POSIX), CurlDialect.POSIX)).isEqualTo(once);
        }

        @Test
        void formRoundTripKeepsFieldsAndLosses() {
            CurlCommand command = CurlCodec.parse(
                    "curl -F 'a=1' -F 'file=@./x.csv' " + ORDERS_URL, CurlDialect.POSIX);

            String rendered = CurlCodec.render(command, CurlDialect.POSIX);
            CurlCommand reparsed = CurlCodec.parse(rendered, CurlDialect.POSIX);

            assertThat(reparsed).isEqualTo(command);
            assertThat(reparsed.losses()).isEqualTo(command.losses());
        }
    }
}
