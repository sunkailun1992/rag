package com.kellen.rag.client;

import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.resilience.AttemptPermit;
import com.kellen.resilience.CallRejectedException;
import com.kellen.resilience.ConcurrencyPermit;
import com.kellen.resilience.FleetResilience;
import com.kellen.resilience.HttpFailures;
import com.kellen.traffic.CanaryContext;

/**
 * 按操作分的一个熔断目标（服务间熔断设计稿“rag 调引擎和 Qdrant”）：发请求前占调用方并发名额、过熔断，按“目标 + 泳道”各算各的；泳道取灰度
 * 上下文的标签，没有就是 {@code stable}。rag 调引擎和 Qdrant 不重试，一次调用就是一次尝试。
 *
 * <p>怎么记（设计稿“什么算失败”，HTTP 只看到响应头为止）：收到响应头时，429、502、503、504 记过载，其余状态码是对方答了；没收到响应头就出错的，
 * 按 {@link HttpFailures#category} 归类，连不上、超时、断开记失败，调用方被中断等不计。被拒时请求没有发出，抛现有的
 * {@link ExternalServiceException}，原因是 {@link CallRejectedException}（只带原因、目标和泳道）。</p>
 */
final class OperationBreaker {

    /** 不加熔断（向量化走 LiteLLM）：不占名额，什么也不记。 */
    static final OperationBreaker NONE = new OperationBreaker(null, null, null);

    private static final String STABLE_LANE = "stable";

    /** 对方回 429、502、503、504 时记的失败类别。 */
    private static final String OVERLOADED = "overloaded";

    private final FleetResilience resilience;

    private final String target;

    private final String serviceName;

    /**
     * @param resilience  熔断与并发上限；{@code off} 档什么也不记
     * @param target      目标名，如 {@code qdrant.interactive}
     * @param serviceName 被拒时异常里的服务名，与这个客户端其余失败一致
     */
    OperationBreaker(FleetResilience resilience, String target, String serviceName) {
        this.resilience = resilience;
        this.target = target;
        this.serviceName = serviceName;
    }

    /**
     * 占名额、过熔断，拿到这次尝试；用完关掉。
     *
     * @return 这次尝试
     * @throws ExternalServiceException 并发已满或熔断打开，请求没有发出
     */
    Attempt enter() {
        if (resilience == null) {
            return new Attempt(ConcurrencyPermit.NONE, AttemptPermit.NONE);
        }
        String lane = lane();
        ConcurrencyPermit slot;
        try {
            slot = resilience.enterCall(target, lane);
        } catch (CallRejectedException rejected) {
            throw ExternalServiceException.connectionFailure(serviceName, rejected);
        }
        boolean entered = false;
        try {
            Attempt attempt = new Attempt(slot, resilience.enterAttempt(target, lane));
            entered = true;
            return attempt;
        } catch (CallRejectedException rejected) {
            throw ExternalServiceException.connectionFailure(serviceName, rejected);
        } finally {
            if (!entered) {
                slot.close();
            }
        }
    }

    private static String lane() {
        CanaryContext.Snapshot snapshot = CanaryContext.get();
        return snapshot == null || snapshot.grant() == null ? STABLE_LANE : snapshot.grant().tag();
    }

    /**
     * 放行的一次尝试：只认第一次登记的结果，响应头在 HTTP 客户端的线程上登记也可以。关掉时归还并发名额，没登记过结果的按不计处理。
     */
    static final class Attempt implements AutoCloseable {

        private final ConcurrencyPermit slot;

        private final AttemptPermit permit;

        private Attempt(ConcurrencyPermit slot, AttemptPermit permit) {
            this.slot = slot;
            this.permit = permit;
        }

        /**
         * 收到响应头。
         *
         * @param status HTTP 状态码
         */
        void answered(int status) {
            if (HttpFailures.countsAsFailure(status)) {
                permit.failed(OVERLOADED);
            } else {
                permit.succeeded();
            }
        }

        /**
         * 没收到响应头就出错。
         *
         * @param failure 发送或等待时的异常
         */
        void failed(Throwable failure) {
            HttpFailures.category(failure).ifPresentOrElse(permit::failed, permit::ignored);
        }

        @Override
        public void close() {
            permit.ignored();
            slot.close();
        }
    }
}
