"""一次构建里所有抽取 worker 共用的等待规则；只决定什么时候能再发请求，不碰请求和回答的内容。"""

import asyncio
import time

# 限流没给 Retry-After 时 4 秒起翻倍、最多 60 秒；给了就按它，夹在 1–120 秒之间。
LIMIT_PAUSE_SECONDS = 4
LIMIT_PAUSE_MAX_SECONDS = 60
RETRY_AFTER_MIN_SECONDS = 1
RETRY_AFTER_MAX_SECONDS = 120
# 超时、断连、5xx 只影响这一片：2 秒起翻倍、最多 60 秒，连续这么多次才算失败。
TRANSIENT_ATTEMPTS = 6
TRANSIENT_PAUSE_SECONDS = 2
TRANSIENT_PAUSE_MAX_SECONDS = 60


class ModelPacing:
    """限流针对整把密钥，一处被限就全部停下；暂时故障由各片自己退避。"""

    def __init__(self, clock=time.monotonic, sleep=asyncio.sleep):
        self.clock, self.sleep = clock, sleep
        self.resume_at = 0.0
        self.step = LIMIT_PAUSE_SECONDS
        # 同时在途的请求算同一波：一波里回来几个 429 都只升级一次。
        self.wave = 0

    async def turn(self) -> int:
        """等到可以发请求，返回这次请求属于哪一波；等待期间可以随时取消。"""
        while (left := self.resume_at - self.clock()) > 0:
            await self.sleep(left)
        return self.wave

    def limited(self, wave: int, retry_after: float | None = None) -> None:
        """记一次限流，把所有 worker 的下一次请求往后推；没有次数上限，由构建总时限兜底。"""
        first = wave == self.wave
        if retry_after is not None:
            pause = min(max(retry_after, RETRY_AFTER_MIN_SECONDS), RETRY_AFTER_MAX_SECONDS)
        elif first:
            pause, self.step = self.step, min(self.step * 2, LIMIT_PAUSE_MAX_SECONDS)
        else:
            return
        if first:
            self.wave += 1
        # 只往后推：晚到的短等待不能缩短已经定下的长等待。
        self.resume_at = max(self.resume_at, self.clock() + pause)

    def succeeded(self) -> None:
        """模型正常回答过一次，下次限流重新从 4 秒起；已经在等的不提前结束。"""
        self.step = LIMIT_PAUSE_SECONDS

    async def back_off(self, failures: int) -> None:
        """同一片连续第几次暂时故障就等多久；别的片照常发请求。"""
        await self.sleep(min(TRANSIENT_PAUSE_SECONDS * 2 ** (failures - 1), TRANSIENT_PAUSE_MAX_SECONDS))
