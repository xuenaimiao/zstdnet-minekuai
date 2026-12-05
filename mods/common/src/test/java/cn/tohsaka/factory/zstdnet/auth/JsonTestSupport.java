package cn.tohsaka.factory.zstdnet.auth;

/** 测试辅助：让其它包的测试也能用（包私有的）MiniJson 校验 JSON 文本组件。 */
public final class JsonTestSupport {
    private JsonTestSupport() {
    }

    public static Object parse(String json) {
        return MiniJson.parse(json);
    }
}
