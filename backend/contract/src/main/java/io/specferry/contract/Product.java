package io.specferry.contract;

/**
 * 产品标识。三个组合入口（server / agent / cli）共用。
 *
 * <p>包名 {@code io.specferry} 与产品名均为拟定，公开发布前另做名称、商标与包名核验（docs/00）。
 */
public final class Product {

    public static final String NAME = "SpecFerry";

    public static final String NAME_ZH = "契约舟";

    /** 对外 API 路径版本，对应 {@code /api/v1}。 */
    public static final String API_VERSION = "v1";

    private Product() {
    }
}
