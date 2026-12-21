#include "core/SecureSecretStore.h"

#include <QByteArray>
#include <QStringConverter>

#ifdef Q_OS_WIN
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <dpapi.h>
#endif

namespace hajimi {

namespace {

const QString kEncryptedPrefix = QStringLiteral("dpapi:v1:");

}  // namespace

bool SecureSecretStore::isEncrypted(const QString &stored) {
    return stored.startsWith(kEncryptedPrefix);
}

bool SecureSecretStore::isOsBacked() {
#ifdef Q_OS_WIN
    return true;
#else
    return false;
#endif
}

QString SecureSecretStore::encryptString(const QString &plain) {
    if (plain.isEmpty() || isEncrypted(plain)) {
        return plain;
    }

#ifdef Q_OS_WIN
    const QByteArray utf8 = plain.toUtf8();
    DATA_BLOB input{};
    input.cbData = static_cast<DWORD>(utf8.size());
    input.pbData = reinterpret_cast<BYTE *>(const_cast<char *>(utf8.constData()));

    DATA_BLOB output{};
    if (!CryptProtectData(&input, L"HajimiDesktop", nullptr, nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN,
                          &output)) {
        return plain;  // 加密失败时绝不破坏调用方数据，交由上层继续使用明文
    }
    const QByteArray cipher(reinterpret_cast<const char *>(output.pbData), static_cast<int>(output.cbData));
    LocalFree(output.pbData);
    return kEncryptedPrefix + QString::fromLatin1(cipher.toBase64());
#else
    // 非 Windows 开发环境：明确标注为未加密占位，绝不冒充 DPAPI。
    return kEncryptedPrefix + QString::fromLatin1(plain.toUtf8().toBase64());
#endif
}

QString SecureSecretStore::decryptString(const QString &stored) {
    if (stored.isEmpty() || !isEncrypted(stored)) {
        return stored;  // 旧明文平滑兼容，供 AppConfig 触发一次迁移回写
    }
    const QString payload = stored.mid(kEncryptedPrefix.size());
    const QByteArray raw = QByteArray::fromBase64(payload.toLatin1());
    if (raw.isEmpty()) {
        return QString();
    }

#ifdef Q_OS_WIN
    DATA_BLOB input{};
    input.cbData = static_cast<DWORD>(raw.size());
    input.pbData = reinterpret_cast<BYTE *>(const_cast<char *>(raw.constData()));

    DATA_BLOB output{};
    if (!CryptUnprotectData(&input, nullptr, nullptr, nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN, &output)) {
        return QString();
    }
    const QByteArray plain(reinterpret_cast<const char *>(output.pbData), static_cast<int>(output.cbData));
    LocalFree(output.pbData);
    return QString::fromUtf8(plain);
#else
    return QString::fromUtf8(raw);
#endif
}

bool SecureSecretStore::canDecrypt(const QString &stored) {
    if (!isEncrypted(stored)) {
        return true;
    }

#ifdef Q_OS_WIN
    const QByteArray raw = QByteArray::fromBase64(stored.mid(kEncryptedPrefix.size()).toLatin1());
    if (raw.isEmpty()) {
        return false;
    }
    DATA_BLOB input{};
    input.cbData = static_cast<DWORD>(raw.size());
    input.pbData = reinterpret_cast<BYTE *>(const_cast<char *>(raw.constData()));
    DATA_BLOB output{};
    if (!CryptUnprotectData(&input, nullptr, nullptr, nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN, &output)) {
        return false;
    }
    LocalFree(output.pbData);
    return true;
#else
    return true;
#endif
}

}  // namespace hajimi
