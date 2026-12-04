package ms.bd.c;

/**
 * libmetasec_ml.so 需要的 Java 环境。
 *
 * 原生库通过 JNI 回调 {@code m.b(...)} 读取设备/版本/时间信息；这里返回的值
 * 与桌面端 unidbg 签名服务里 IdleFQ.handleMSMethod 的返回值保持一致。
 */
public class m {

    /** assets/ms_16777218.bin，由 MobileApi 启动时读入。 */
    public static byte[] cert;

    /** 由 libmetasec_ml.so 的 JNI_OnLoad 注册。 */
    public static native Object a(int i, int i2, long j, String s, Object o);

    public static Object b(int i, int i2, long j, String s, Object o) {
        switch (i) {
            case 65539:            // 0x10003：.msdata 路径
                return "/data/user/0/com.dragon.read.oversea.gp/files/.msdata";
            case 0x2000001:
            case 0x2000002:
                return Boolean.TRUE;
            case 0x1000010:
                return 68132;
            case 0x1000011:
                return "6.8.1.32";
            case 0x1000002:
                return cert;
            case 0x1000000E:
                return System.currentTimeMillis();
            default:
                return null;
        }
    }
}
