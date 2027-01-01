package com.kellen.rag.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Python 引擎连接与解析开关；检索和图谱只使用当前引擎实现。 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "rag.engine")
public class RagEngineProperties {
    /** PDF/图片解析开关；Office 继续使用 Java 结构化解析。 */
    private boolean parseEnabled;
    /**
     * 提交构建、查询与删除屏障的 HTTP 总时限，毫秒，取 100–60000，改后重启 rag 生效；不复用检索预算。缺省 7000：页面等 10 秒、网关等 9 秒，
     * 构建在引擎里排队执行，提交很快（服务间熔断设计稿“超时”）。
     */
    private int graphTimeoutMillis = 7000;
    /** 构建状态查询的 HTTP 总时限，毫秒。 */
    private int graphStatusTimeoutMillis = 3500;
    /** 服务端可信配置的 HTTP(S) 根地址，不能来自终端用户。 */
    private String baseUrl;
    /** 解析 HTTP 总超时，毫秒。 */
    private int parseTimeoutMillis = 60000;
    /** 检索 HTTP 总超时，最多 3500 毫秒，预留上游 5 秒预算。 */
    private int retrievalTimeoutMillis = 3500;
    /** 引擎响应上限，字节，压缩过的按解开后算；防止异常响应耗尽 Java 堆。 */
    private int maxResponseBytes = 16 * 1024 * 1024;
    /** 单文档最大返回切片数；超过则整体拒绝，不截断后伪称成功。 */
    private int maxChunks = 1000;
}
