package com.casamila.ime;

/**
 * 把“继续收集消息”和“用户正在查看结果”分开。
 * 主线程调用：只有左滑等明确查看操作调用 open；收起键盘、返回键盘、右滑选项目或点测时调用 hide。
 * 剪贴板事件和请求完成只允许刷新已打开的面板，不能自行调用 open。
 */
final class ProjectResultDisplayPolicy {
    private boolean open;

    void open() { open = true; }
    void hide() { open = false; }
    boolean isOpen() { return open; }

    /** 结果完成、重读剪贴板或重新出现键盘都不能代替用户的查看动作。 */
    boolean canRefresh(boolean keyboardShown, String editorPackage, boolean sensitive) {
        return open && keyboardShown && isWechat(editorPackage) && !sensitive;
    }

    /** 已选择项目后的采集允许在键盘收起时继续；项目会话和TTL由调用方核对。 */
    boolean canCollect(boolean destroyed, String editorPackage, boolean sensitive, boolean pickerVisible) {
        return !destroyed && isWechat(editorPackage) && !sensitive && !pickerVisible;
    }

    private static boolean isWechat(String editorPackage) {
        return "com.tencent.mm".equals(editorPackage);
    }
}
