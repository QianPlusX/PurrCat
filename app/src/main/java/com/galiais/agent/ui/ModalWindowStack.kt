package com.galiais.agent.ui

import androidx.compose.runtime.mutableIntStateOf

/**
 * 进程级弹窗窗口栈：记录独立窗口弹窗（底部抽屉、全屏编辑器等）的显示顺序。
 *
 * 同一时刻只允许最上层弹窗可见。后显示的弹窗必须完全盖住先显示的弹窗，
 * 因此非顶层窗口整体隐藏，等顶层关闭后再恢复，避免两层弹窗内容互相透出。
 */
internal object ModalWindowStack {
    private val order = ArrayList<Any>()
    private val revision = mutableIntStateOf(0)

    /** 注册弹窗窗口并把它提升到栈顶。 */
    fun push(key: Any) {
        order.removeAll { it === key }
        order.add(key)
        revision.value++
    }

    /** 移除已经关闭的弹窗窗口。 */
    fun pop(key: Any) {
        if (order.removeAll { it === key }) revision.value++
    }

    /** 判断指定弹窗窗口是否为当前最上层。 */
    fun isTop(key: Any): Boolean {
        revision.intValue
        return order.lastOrNull() === key
    }

    /** 当前弹窗窗口层数，用于自检与回归测试。 */
    fun depth(): Int {
        revision.intValue
        return order.size
    }
}
