package org.panboost.core.network

/**
 * 风控事件日志出口（v0.12）。
 *
 * 拦截器/会话层不直接依赖 Android AppLog（依赖 Context 无法在
 * JVM 单测中构造）——统一走本接口，DI 层桥接到 AppLog 的
 * `risk` 标签通道；单测注入 RecordingLog 断言事件序列。
 */
interface RiskLog {
    fun info(msg: String)
    fun warn(msg: String)
    fun error(msg: String)

    /** 无操作实现（测试/禁用日志场景）。 */
    object None : RiskLog {
        override fun info(msg: String) {}
        override fun warn(msg: String) {}
        override fun error(msg: String) {}
    }
}
