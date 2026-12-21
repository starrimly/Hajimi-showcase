#pragma once

#include <QString>

namespace hajimi {

/**
 * 全局统一脱敏工具。
 *
 * 所有模块在「隐私护盾」开启时都调用这里的函数，保证 IP / URL / 证书指纹 / Token / 金额
 * 的显示方式完全一致：
 *   - IP:   10.•••.•••.121
 *   - URL:  https://s***.cn/•••
 *   - 指纹: a1b2c3…f9e8d7（仅保留首尾 6 位）
 *   - 密钥: 前缀 + ••••••••
 *   - 金额: ••••
 */
QString maskIpAddress(const QString &ip);

/** 仅保留协议、主机首字符、顶级域与“存在路径”提示，绝不泄露完整域名与探针路径。 */
QString maskUrl(const QString &url);

/** 仅保留首尾 edgeChars 位（默认各 6 位），中间用省略号连接。 */
QString maskFingerprint(const QString &fingerprint, int edgeChars = 6);

/** visiblePrefix 为 0 时全部遮蔽；否则保留前 visiblePrefix 位明文。 */
QString maskSecret(const QString &secret, int visiblePrefix = 0);

/** 金额、余额、消耗数字统一遮蔽。 */
QString maskMoney(const QString &money);

/**
 * 写入本地 alerts.json 前的清洗：移除 URL 路径与查询参数、Bearer Token、常见密钥字段。
 * 任何告警详情都不会把完整探针地址、配对令牌或 API Key 落盘。
 */
QString scrubSensitiveText(const QString &text);

}  // namespace hajimi
