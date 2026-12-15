// 在 Shizuku 提供的 shell 身份进程里只读访问录音机私有目录。
package com.local.tgphotosync;

interface IRecorderFiles {
    // Shizuku 约定的销毁方法编号：解绑时结束进程。
    void destroy() = 16777114;

    // 每项为「相对路径\t大小\t修改时间毫秒」，只含录音文件。
    List<String> list() = 1;

    // 只读打开录音机目录内的一个录音文件；路径越界时返回 null。
    ParcelFileDescriptor open(String relativePath) = 2;
}
