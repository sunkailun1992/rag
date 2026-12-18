package com.kellen.rag.client;

/**
 * 调 Qdrant 的操作分两类，各算各的熔断与限时（服务间熔断设计稿“rag 调引擎和 Qdrant”）。
 *
 * <p>同一个读写方法两类都在用（比如分页读取和改状态），由调用方按业务操作选：上传与校验一次可以占几十秒，拿来当试探会堵住页面在等的操作，
 * 所以单独熔断。</p>
 */
public enum VectorWorkload {

    /** 文档列表、切片、删除与图谱：页面在等，每次请求按 {@code rag.vector.interactive-timeout-millis} 限时。 */
    INTERACTIVE("qdrant.interactive"),

    /** 上传与校验：每次请求的限时照旧（15–120 秒）。 */
    BULK("qdrant.bulk");

    private final String target;

    VectorWorkload(String target) {
        this.target = target;
    }

    /**
     * 熔断目标名，配置与指标里用。
     *
     * @return {@code qdrant.interactive} 或 {@code qdrant.bulk}
     */
    public String target() {
        return target;
    }
}
