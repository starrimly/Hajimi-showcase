#pragma once

#include <QString>

namespace hajimi {

/**
 * Windows DPAPI（CryptProtectData / CryptUnprotectData）静态密钥保护。
 *
 * 密文格式：`dpapi:v1:<base64>`，作用域绑定当前 Windows 登录用户（CRYPTPROTECT_UI_FORBIDDEN），
 * 复制到其他账户或其他机器后无法解密。
 *
 * `decryptString()` 对不以 `dpapi:v1:` 开头的输入原样返回，因此旧版明文 `config.json`
 * 可以在加载时被平滑读出，再由 AppConfig 立即安全回写为密文。
 *
 * 非 Windows 平台（仅用于开发与单元测试）退化为带前缀的 base64 可逆编码，
 * 明确不提供机密性保证，且不会声称自己提供。
 */
class SecureSecretStore {
public:
    static constexpr const char *kPrefix = "dpapi:v1:";

    /** 加密明文；空串原样返回，已加密的输入不会被二次加密。 */
    static QString encryptString(const QString &plain);
    /** 解密存储值；非 `dpapi:v1:` 前缀视为旧明文并原样返回（便于自动迁移）。 */
    static QString decryptString(const QString &stored);

    static bool isEncrypted(const QString &stored);
    /** 当前平台是否具备真实的操作系统级加密（Windows DPAPI）。 */
    static bool isOsBacked();

    /** 该存储值能否被当前用户解密（用于判断是否来自其他账户/机器的密文）。 */
    static bool canDecrypt(const QString &stored);
};

}  // namespace hajimi
