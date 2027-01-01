package com.janeasystems.rn_nodejs_mobile;

/**
 * Node.js 嵌入桥（JNI 符号绑定）。
 *
 * <p>类名与包名不能改：native-lib.cpp 里的 JNI 符号
 * （Java_com_janeasystems_rn_1nodejs_1mobile_...）是按这个全限定名生成的。
 */
public class RNNodeJsMobileModule {

    static {
        System.loadLibrary("nodejs-bridge");
        System.loadLibrary("node");
    }

    /** native-lib.cpp 按名字回调这里；本 App 不用消息通道，但方法必须在。 */
    public static void sendMessageToApplication(String channel, String message) { }

    /** 启动 Node 运行时（阻塞直到 node 退出；调用方必须放在独立线程）。 */
    public native int startNodeWithArguments(String[] arguments,
                                                 String modulesPath,
                                                 boolean option_redirectOutputToLogcat);

    public native void registerNodeDataDirPath(String dataDir);
}
