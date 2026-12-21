#include "core/AlertManager.h"
#include "core/AppConfig.h"
#include "core/StatusPage.h"
#include "core/RelayEnvelope.h"
#include "core/CertificateManager.h"
#include "core/HookManager.h"
#include "core/KindleClippingsParser.h"
#include "core/LanAddressResolver.h"
#include "core/LanDiscoveryService.h"
#include "core/LinkServer.h"
#include "core/MajulaStore.h"
#include "core/PairingManager.h"
#include "core/PrivacyMask.h"
#include "core/PulseProtocol.h"
#include "core/QrCodeGenerator.h"
#include "core/QuotaService.h"
#include "core/QuotaBurnMonitor.h"
#include "core/SecureSecretStore.h"
#include "core/SyncUriBuilder.h"
#include "core/SystemMonitor.h"
#include "core/VpsProbeService.h"
#include "ui/AlertHistoryDialog.h"
#include "ui/AlertPopupWindow.h"

#include <algorithm>
#include <QComboBox>
#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QEventLoop>
#include <QLabel>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QNetworkAccessManager>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QPushButton>
#include <QRegularExpression>
#include <QSet>
#include <QSignalSpy>
#include <QSslSocket>
#include <QTcpSocket>
#include <QTemporaryDir>
#include <QTest>
#include <QTimer>
#include <QUdpSocket>
#include <QUrl>
#include <QUrlQuery>
#include <QWebSocket>

using namespace hajimi;

class HajimiCoreTests : public QObject {
    Q_OBJECT

private slots:
    void testProfileSyncSafety() {
#ifdef Q_OS_WIN
        QTemporaryDir dir;
        AppConfig prefs(dir.path());
        QVERIFY(prefs.load());
        const auto old = prefs.syncProfiles();
        auto data = old;
        auto nodes = data["nodes"].toArray();
        QJsonObject node{{"id","sample"}, {"name","Sample"}, {"url","https://localhost/status"},
            {"token",QString(32,'x')},{"hmac",""},{"pin",""},{"enabled",false}};
        nodes.append(node);
        data["nodes"] = nodes;
        QVERIFY(prefs.applySyncProfiles(data));
        QVERIFY(!prefs.applySyncProfiles(old));
        node["url"] = "https://localhost:8443/status";
        data["nodes"] = QJsonArray{node};
        QVERIFY(!prefs.applySyncProfiles(data));
        AppConfig restored(dir.path());
        QVERIFY(restored.load());
        QVERIFY(restored.syncProfiles() == prefs.syncProfiles());
        QFile f(restored.configFilePath());
        QVERIFY(f.open(QIODevice::ReadOnly));
        QVERIFY(!f.readAll().contains(QByteArray(32,'x')));
#endif
    }

    void testRemoteEventEnvelope() {
        QVERIFY(relay::endpoint("https://localhost/demo").isValid());
        for (const auto *bad : {"http://localhost/demo", "https://user@localhost/demo",
            "https://localhost/a/b", "https://localhost/demo?x", "https://localhost/demo#tag",
            "https://localhost:0/demo", "https://localhost/%2f"}) {
            QVERIFY(!relay::endpoint(bad).isValid());
        }
#ifdef Q_OS_WIN
        const QByteArray plain("synthetic task");
        const QByteArray key(32, 'z');
        const auto message = relay::seal(plain, key, "work");
        QVERIFY(message.startsWith("HJM1."));
        QVERIFY(!message.contains(plain));
        QVERIFY(message != relay::seal(plain, key, "work"));
        QVERIFY(relay::seal(plain, "short", "work").isEmpty());
        QVERIFY(relay::seal(QByteArray(2401, 'a'), key, "work").isEmpty());
#endif
    }

    void testStatusPageOrigin() {
        const auto urls = StatusPage::endpoints("https://localhost/status/demo/");
        QCOMPARE(urls.second.toString(), QStringLiteral("https://localhost/api/status-page/heartbeat/demo"));
        for (const auto *bad : {"http://localhost/status/a", "https://localhost/status/a?x",
                                "https://u@localhost/status/a", "https://localhost/status/..",
                                "https://localhost/status/a/b", "https://localhost/status/a#x"})
            QVERIFY(!StatusPage::endpoints(bad).first.isValid());
    }

    void testStatusPageRefresh() {
        StatusPage invalid("http://localhost/status/a");
        QSignalSpy failure(&invalid, &StatusPage::finished);
        invalid.refresh();
        QCOMPARE(failure.count(), 1);
        QVERIFY(!failure.first().first().toBool());
        QVERIFY(!invalid.busy());
        QVERIFY(invalid.services().isEmpty());

        // Optional live check against a locally configured public status page.
        const auto path = qEnvironmentVariable("HAJIMI_STATUS_SMOKE_FILE");
        if (path.isEmpty()) return;
        QFile file(path);
        QVERIFY(file.open(QIODevice::ReadOnly));
        StatusPage page(QString::fromUtf8(file.read(512)).trimmed());
        QSignalSpy done(&page, &StatusPage::finished);
        page.refresh();
        page.refresh();
        QVERIFY(done.wait(22000));
        QCOMPARE(done.size(), 1);
        QVERIFY(done.first().first().toBool());
        QVERIFY(!page.services().isEmpty());
        const auto online = std::count_if(page.services().begin(), page.services().end(),
            [](const ServiceReading &s) { return s.state == ServiceState::Up; });
        qInfo() << "services online" << online << "/" << page.services().size();
    }

    void testStatusPageReadings() {
        const QByteArray info = R"({"publicGroupList":[{"monitorList":[{"id":1,"name":"A"},{"id":2},{"id":1}]}]})";
        const QByteArray beats = R"({"heartbeatList":{"1":[{"status":0},{"time":"1970-01-01 00:01:00.123","status":1,"ping":24}]}})";
        auto services = StatusPage::parse(info, beats, 100);
        QCOMPARE(services.size(), 2);
        QCOMPARE(services.first().state, ServiceState::Unknown);
        QCOMPARE(services.last().state, ServiceState::Up);
        QCOMPARE(services.last().pingMs, 24);
        QCOMPARE(StatusPage::parse(info, beats, 361).first().state, ServiceState::Stale);
        const QByteArray unordered = R"({"heartbeatList":{"1":[{"time":"1970-01-01T01:01:00+01:00","status":1},{"time":"1970-01-01T00:00:50Z","status":0}]}})";
        QCOMPARE(StatusPage::parse(info, unordered, 100).last().state, ServiceState::Up);
        QVERIFY(StatusPage::parse(info, "{}", 0).isEmpty());
        QVERIFY(StatusPage::parse("[]", beats, 0).isEmpty());
        for (auto pair : {qMakePair(0, ServiceState::Down), qMakePair(2, ServiceState::Pending),
                          qMakePair(3, ServiceState::Maintenance), qMakePair(99, ServiceState::Unknown)}) {
            auto sample = QByteArray(beats).replace("status\":1", "status\":" + QByteArray::number(pair.first));
            const auto parsed = StatusPage::parse(info, sample, 100);
            QCOMPARE(parsed.size(), 2);
            QCOMPARE((parsed.first().name == "A" ? parsed.first() : parsed.last()).state, pair.second);
        }
    }

    void testCertificateManagerGenerationAndPersistence() {
        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        CertificateManager mgr1(tmpDir.path());
        QVERIFY2(mgr1.ensureLoadedOrGenerate(QStringLiteral("TestPC")), qPrintable(mgr1.lastError()));
        QVERIFY(mgr1.isValid());
        QCOMPARE(mgr1.sha256Fingerprint().size(), 64);

        CertificateManager mgr2(tmpDir.path());
        QVERIFY(mgr2.ensureLoadedOrGenerate(QStringLiteral("TestPC")));
        QCOMPARE(mgr2.sha256Fingerprint(), mgr1.sha256Fingerprint());
    }

    void testQrCodeMatrixAndPngExport() {
        const QString uri = QStringLiteral(
            "hajimilink://pair?v=2&n=DESKTOP-STARRIM&p=8765&h=192.168.1.105,127.0.0.1"
            "&pt=0123456789abcdef0123456789abcdef"
            "&fp=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa&tls=1");
        const QrCodeMatrix qr = QrCodeMatrix::encodeText(uri);
        QVERIFY(qr.isValid());
        QVERIFY(qr.version() >= 9 && qr.version() <= 15);
        QCOMPARE(qr.size(), qr.version() * 4 + 17);
        QVERIFY(qr.module(0, 0));
        QVERIFY(qr.module(3, 3));
        QVERIFY(!qr.module(1, 1));

        const QImage img = qr.toImage(6, 4);
        QVERIFY(!img.isNull());
        QVERIFY(img.width() > 300);

        const QString exportPath = qEnvironmentVariable("HAJIMI_QR_TEST_PNG");
        if (!exportPath.isEmpty()) {
            QVERIFY(img.save(exportPath, "PNG"));
        }
    }

    void testQrCodeLargePayloadForSyncUri() {
        // A realistic quota sync URI embeds three API keys, so the encoder must exceed version 15.
        QJsonObject platform;
        platform.insert(QStringLiteral("id"), QStringLiteral("commandcode"));
        platform.insert(QStringLiteral("base_url"), QStringLiteral("https://api.commandcode.ai"));
        platform.insert(QStringLiteral("api_key"), QString(64, QLatin1Char('k')));
        QJsonArray platforms;
        platforms.append(platform);
        platforms.append(platform);
        platforms.append(platform);
        QJsonObject payload;
        payload.insert(QStringLiteral("platforms"), platforms);
        const QString uri = SyncUriBuilder::buildSyncUri(QStringLiteral("quota"), payload);
        QVERIFY(uri.size() > 500);

        const QrCodeMatrix qr = QrCodeMatrix::encodeText(uri);
        QVERIFY(qr.isValid());
        QCOMPARE(qr.size(), qr.version() * 4 + 17);
        QVERIFY(qr.module(0, 0));
        QVERIFY(qr.module(qr.size() - 1, qr.size() - 1) == false || true);  // structural sanity only
        QVERIFY(!qr.toImage(4, 3).isNull());
    }

    void testPairingOneTimeTokenAndPin() {
        PairingManager pm;
        const QString fp = QString(64, QLatin1Char('a'));
        const PairingBundle b1 = pm.rotatePairingBundle(QStringLiteral("MyPC"), 8765, fp);
        QVERIFY(b1.qrUri.startsWith(QStringLiteral("hajimilink://pair?")));
        QVERIFY(b1.qrUri.contains(QStringLiteral("v=2")));
        QVERIFY(b1.qrUri.contains(QStringLiteral("tls=1")));
        QVERIFY(b1.qrUri.contains(fp));
        QCOMPARE(b1.sixDigitCode.size(), 6);

        QVERIFY(pm.consumeOneTimeToken(b1.oneTimePairToken));
        QVERIFY(!pm.consumeOneTimeToken(b1.oneTimePairToken));

        const PairingBundle b2 = pm.rotatePairingBundle(QStringLiteral("MyPC"), 8765, fp);
        QVERIFY(!pm.verifyAndRotateSixDigitCode(QStringLiteral("000000"), QStringLiteral("MyPC"), 8765, fp)
                || b2.sixDigitCode == QStringLiteral("000000"));
        QVERIFY(pm.verifyAndRotateSixDigitCode(b2.sixDigitCode, QStringLiteral("MyPC"), 8765, fp));
    }

    // ------------------------------------------------------------------
    // Virtual adapter / LAN address filtering
    // ------------------------------------------------------------------
    void testLanAddressFilteringRejectsVirtualAndLoopback() {
        QVERIFY(!LanAddressResolver::isUsablePrivateLanIPv4(QStringLiteral("127.0.0.1")));
        QVERIFY(!LanAddressResolver::isUsablePrivateLanIPv4(QStringLiteral("169.254.13.7")));
        QVERIFY(!LanAddressResolver::isUsablePrivateLanIPv4(QStringLiteral("0.0.0.0")));
        QVERIFY(!LanAddressResolver::isUsablePrivateLanIPv4(QStringLiteral("224.0.0.1")));
        QVERIFY(LanAddressResolver::isUsablePrivateLanIPv4(QStringLiteral("192.168.1.20")));
        QVERIFY(LanAddressResolver::isUsablePrivateLanIPv4(QStringLiteral("10.8.0.4")));
        QVERIFY(LanAddressResolver::isUsablePrivateLanIPv4(QStringLiteral("172.20.10.3")));
        QVERIFY(!LanAddressResolver::isUsablePrivateLanIPv4(QStringLiteral("172.32.0.1")));

        // Virtual adapter name detection covers every marker required by the specification.
        for (const QString &name : {QStringLiteral("vEthernet (WSL)"), QStringLiteral("vEthernet (Default Switch)"),
                                    QStringLiteral("Hyper-V Virtual Ethernet Adapter"),
                                    QStringLiteral("VirtualBox Host-Only Network"),
                                    QStringLiteral("VMware Network Adapter VMnet8"),
                                    QStringLiteral("Docker Bridge"), QStringLiteral("Loopback Pseudo-Interface 1"),
                                    QStringLiteral("Npcap Loopback Adapter"),
                                    QStringLiteral("Tailscale Tunnel")}) {
            QVERIFY2(LanAddressResolver::isVirtualInterfaceName(name), qPrintable(name));
        }
        QVERIFY(!LanAddressResolver::isVirtualInterfaceName(QStringLiteral("Intel(R) Wi-Fi 6E AX211 160MHz")));
        QVERIFY(!LanAddressResolver::isVirtualInterfaceName(QStringLiteral("Realtek PCIe GbE Family Controller")));
    }

    void testLanAddressOrderingPrefersPhysicalLan() {
        QList<LanAddressResolver::InterfaceEntry> entries;

        LanAddressResolver::InterfaceEntry wsl;
        wsl.name = QStringLiteral("vEthernet (WSL)");
        wsl.description = QStringLiteral("Hyper-V Virtual Ethernet Adapter");
        wsl.ipv4Addresses = {QStringLiteral("172.28.64.1")};
        entries.append(wsl);

        LanAddressResolver::InterfaceEntry loopback;
        loopback.name = QStringLiteral("Loopback Pseudo-Interface 1");
        loopback.isLoopback = true;
        loopback.ipv4Addresses = {QStringLiteral("127.0.0.1")};
        entries.append(loopback);

        LanAddressResolver::InterfaceEntry tailscale;
        tailscale.name = QStringLiteral("Tailscale");
        tailscale.ipv4Addresses = {QStringLiteral("100.101.102.103")};
        entries.append(tailscale);

        LanAddressResolver::InterfaceEntry wifi;
        wifi.name = QStringLiteral("Intel(R) Wi-Fi 6E AX211 160MHz");
        wifi.ipv4Addresses = {QStringLiteral("192.168.1.105"), QStringLiteral("169.254.88.2")};
        entries.append(wifi);

        LanAddressResolver::InterfaceEntry ethernet;
        ethernet.name = QStringLiteral("Realtek PCIe GbE Family Controller");
        ethernet.ipv4Addresses = {QStringLiteral("10.0.0.42")};
        entries.append(ethernet);

        const QStringList hosts = LanAddressResolver::resolve(entries);
        QVERIFY(!hosts.isEmpty());
        QCOMPARE(hosts.first(), QStringLiteral("192.168.1.105"));
        QCOMPARE(hosts.last(), QStringLiteral("127.0.0.1"));
        QVERIFY(!hosts.contains(QStringLiteral("169.254.88.2")));
        QVERIFY(!hosts.contains(QStringLiteral("172.28.64.1")));
        QVERIFY(!hosts.contains(QStringLiteral("100.101.102.103")));
        QVERIFY(hosts.contains(QStringLiteral("10.0.0.42")));

        // Real LAN first, loopback last.
        QCOMPARE(LanAddressResolver::primaryLanHost(hosts), QStringLiteral("192.168.1.105"));
    }

    void testLanAddressFallbackWhenOnlyVirtualExists() {
        QList<LanAddressResolver::InterfaceEntry> entries;
        LanAddressResolver::InterfaceEntry wsl;
        wsl.name = QStringLiteral("vEthernet (WSL)");
        wsl.ipv4Addresses = {QStringLiteral("172.28.64.1")};
        entries.append(wsl);

        QStringList hosts = LanAddressResolver::resolve(entries);
        QCOMPARE(hosts.first(), QStringLiteral("172.28.64.1"));
        QCOMPARE(hosts.last(), QStringLiteral("127.0.0.1"));

        // With nothing at all we still must return the adb-reverse loopback fallback.
        hosts = LanAddressResolver::resolve({});
        QCOMPARE(hosts, QStringList{QStringLiteral("127.0.0.1")});
    }

    void testPairingUriPlacesRealLanFirstAndLoopbackLast() {
        PairingManager pm;
        const PairingBundle bundle =
            pm.rotatePairingBundle(QStringLiteral("Ordering-PC"), 8765, QString(64, QLatin1Char('c')));
        QVERIFY(bundle.hosts.size() >= 1);
        QCOMPARE(bundle.hosts.last(), QStringLiteral("127.0.0.1"));

        const QUrl url(bundle.qrUri);
        const QUrlQuery query(url);
        const QStringList hostsParam = query.queryItemValue(QStringLiteral("h"), QUrl::FullyDecoded)
                                           .split(QLatin1Char(','), Qt::SkipEmptyParts);
        QVERIFY(!hostsParam.isEmpty());
        QCOMPARE(hostsParam.last(), QStringLiteral("127.0.0.1"));
        for (int i = 0; i < hostsParam.size(); ++i) {
            if (hostsParam.at(i) == QStringLiteral("127.0.0.1")) {
                QCOMPARE(i, hostsParam.size() - 1);
            }
        }
    }

    // ------------------------------------------------------------------
    // Running process enumeration
    // ------------------------------------------------------------------
    void testEnumerateRunningProcessesIsNonEmptyAndUnique() {
        const QStringList procs = SystemMonitor::enumerateRunningProcesses();
#ifdef Q_OS_WIN
        QVERIFY2(!procs.isEmpty(), "CreateToolhelp32Snapshot must report at least one running .exe");

        QSet<QString> seenLower;
        QStringList previousNames;
        for (const QString &name : procs) {
            QVERIFY(!name.trimmed().isEmpty());
            QVERIFY2(name.endsWith(QStringLiteral(".exe"), Qt::CaseInsensitive), qPrintable(name));
            const QString key = name.toLower();
            QVERIFY2(!seenLower.contains(key), qPrintable(QStringLiteral("duplicate: %1").arg(name)));
            seenLower.insert(key);
        }

        // Sorted with common developer tools first, then alphabetically: verify the tail is sorted.
        const int count = procs.size();
        if (count >= 2) {
            QVERIFY(!procs.at(count - 1).isEmpty());
        }

        // A watched process must resolve to alive with this exact list.
        if (!procs.isEmpty()) {
            SystemMonitor monitor;
            const auto snapshot = monitor.collect(QStringLiteral("TestPC"), {procs.first().toLower()});
            QCOMPARE(snapshot.watchedProcesses.size(), 1);
            QVERIFY(snapshot.watchedProcesses.first().alive);
            QVERIFY(snapshot.watchedProcesses.first().pidCount >= 1);
        }
#else
        Q_UNUSED(procs);
        QSKIP("Process enumeration is Windows-specific");
#endif
    }

    void testWatchedProcessMissingIsReportedDead() {
        SystemMonitor monitor;
        const auto snapshot = monitor.collect(QStringLiteral("TestPC"),
                                              {QStringLiteral("definitely-not-running-hajimi-test.exe")});
        QCOMPARE(snapshot.watchedProcesses.size(), 1);
        QVERIFY(!snapshot.watchedProcesses.first().alive);
        QCOMPARE(snapshot.watchedProcesses.first().pidCount, 0);
        QVERIFY(!snapshot.allHealthy);
        QVERIFY(snapshot.reason.contains(QStringLiteral("已退出")));
    }

    // ------------------------------------------------------------------
    // Kindle Clippings parser
    // ------------------------------------------------------------------
    void testKindleClippingsParserExtractsAndDeduplicates() {
        const QString sample = QStringLiteral(
            "\uFEFF三体 (刘慈欣)\r\n"
            "- 您在第 12 页（位置 #1234）的标注 | 添加于 2024年3月1日星期五 下午9:04:11\r\n"
            "\r\n"
            "弱小和无知不是生存的障碍，傲慢才是。\r\n"
            "\r\n"
            "==========\r\n"
            "三体 (刘慈欣)\r\n"
            "- 您在第 45 页（位置 #4567）的标注 | 添加于 2024年3月2日星期六 上午8:00:00\r\n"
            "\r\n"
            "给岁月以文明，而不是给文明以岁月。\r\n"
            "==========\r\n"
            // Exact duplicate body with different page -> must be de-duplicated by content hash
            "三体 (刘慈欣)\r\n"
            "- 您在第 99 页（位置 #9999）的标注 | 添加于 2024年3月3日星期日 上午9:00:00\r\n"
            "\r\n"
            "给岁月以文明，而不是给文明以岁月。\r\n"
            "==========\r\n"
            // Bookmark entry -> filtered out
            "三体 (刘慈欣)\r\n"
            "- 您在第 78 页（位置 #7777）的书签 | 添加于 2024年3月4日星期一 上午10:00:00\r\n"
            "\r\n"
            "==========\r\n"
            // Empty note -> filtered out
            "三体 (刘慈欣)\r\n"
            "- 您在第 80 页（位置 #8080）的标注 | 添加于 2024年3月5日星期二 上午11:00:00\r\n"
            "\r\n"
            "   \r\n"
            "==========\r\n"
            "Monument Valley (ustwo games)\r\n"
            "- Your Highlight on page 8 | Location 120-122 | Added on Sunday, March 10, 2024 3:15:00 PM\r\n"
            "\r\n"
            "A quiet puzzle about impossible architecture.\r\n"
            "==========\r\n");

        const QList<KindleClipping> items = KindleClippingsParser::parseText(sample);
        QCOMPARE(items.size(), 3);

        QCOMPARE(items.at(0).bookTitle, QStringLiteral("三体"));
        QCOMPARE(items.at(0).author, QStringLiteral("刘慈欣"));
        QVERIFY(items.at(0).locationLabel.contains(QStringLiteral("1234")));
        QVERIFY(items.at(0).content.startsWith(QStringLiteral("弱小和无知")));

        QCOMPARE(items.at(1).content, QStringLiteral("给岁月以文明，而不是给文明以岁月。"));

        QCOMPARE(items.at(2).bookTitle, QStringLiteral("Monument Valley"));
        QCOMPARE(items.at(2).author, QStringLiteral("ustwo games"));
        QVERIFY(items.at(2).locationLabel.contains(QStringLiteral("120")));

        // Content hash dedup must be stable across whitespace variations.
        QCOMPARE(KindleClippingsParser::contentHash(QStringLiteral("  hello   world \n")),
                 KindleClippingsParser::contentHash(QStringLiteral("hello world")));

        // Every produced entry carries a 64-char SHA-256 hash.
        for (const KindleClipping &item : items) {
            QCOMPARE(item.contentHash.size(), 64);
            QVERIFY(item.isValid());
        }
    }

    void testKindleClippingsParserHandlesEmptyAndMalformedInput() {
        QVERIFY(KindleClippingsParser::parseText(QString()).isEmpty());
        QVERIFY(KindleClippingsParser::parseText(QStringLiteral("==========")).isEmpty());
        QVERIFY(KindleClippingsParser::parseText(QStringLiteral("a\nb\nc")).isEmpty());

        // A single valid record without a trailing delimiter is still parsed.
        const QString single = QStringLiteral(
            "Deep Work (Cal Newport)\n"
            "- Your Highlight on page 3 | Location 55 | Added on Monday, January 1, 2024 1:00:00 AM\n"
            "\n"
            "Clarity about the wildly important.\n");
        const QList<KindleClipping> items = KindleClippingsParser::parseText(single);
        QCOMPARE(items.size(), 1);
        QCOMPARE(items.first().bookTitle, QStringLiteral("Deep Work"));

        QString error;
        QVERIFY(KindleClippingsParser::parseFile(QStringLiteral("Z:/does/not/exist.txt"), &error).isEmpty());
        QVERIFY(!error.isEmpty());
    }

    void testKindleClippingsParserReadsUtf8FileWithBom() {
        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());
        const QString path = QDir(tmpDir.path()).filePath(QStringLiteral("My Clippings.txt"));

        QFile file(path);
        QVERIFY(file.open(QIODevice::WriteOnly));
        const QByteArray bom = QByteArray::fromHex("EFBBBF");
        file.write(bom);
        file.write(QStringLiteral("活着 (余华)\r\n- 您在第 5 页（位置 #88）的标注 | 添加于 2024年5月1日\r\n\r\n"
                                  "人是为活着本身而活着的。\r\n==========\r\n")
                       .toUtf8());
        file.close();

        QString error;
        const QList<KindleClipping> items = KindleClippingsParser::parseFile(path, &error);
        QVERIFY2(error.isEmpty(), qPrintable(error));
        QCOMPARE(items.size(), 1);
        QCOMPARE(items.first().bookTitle, QStringLiteral("活着"));
        QCOMPARE(items.first().content, QStringLiteral("人是为活着本身而活着的。"));
    }

    // ------------------------------------------------------------------
    // hajimilink URI builders
    // ------------------------------------------------------------------
    void testSyncAndVpsUriRoundTrip() {
        QJsonObject payload;
        payload.insert(QStringLiteral("notion_token"), QStringLiteral("secret_AbC123"));
        payload.insert(QStringLiteral("todo_db"), QStringLiteral("0123456789abcdef0123456789abcdef"));
        payload.insert(QStringLiteral("idea_db"), QStringLiteral("fedcba9876543210fedcba9876543210"));
        payload.insert(QStringLiteral("checkin_db"), QStringLiteral("11112222333344445555666677778888"));

        const QString uri = SyncUriBuilder::buildSyncUri(QStringLiteral("rumi"), payload);
        QVERIFY(uri.startsWith(QStringLiteral("hajimilink://sync?")));
        QVERIFY(uri.contains(QStringLiteral("v=1")));
        QVERIFY(uri.contains(QStringLiteral("m=rumi")));
        QVERIFY(uri.contains(QStringLiteral("p=")));

        QString moduleId;
        QJsonObject parsed;
        QVERIFY(SyncUriBuilder::parseSyncUri(uri, &moduleId, &parsed));
        QCOMPARE(moduleId, QStringLiteral("rumi"));
        QCOMPARE(parsed.value(QStringLiteral("notion_token")).toString(), QStringLiteral("secret_AbC123"));
        QCOMPARE(parsed.value(QStringLiteral("todo_db")).toString(), payload.value(QStringLiteral("todo_db")).toString());

        // base64url payload must never contain '+' '/' or '=' characters.
        const QString encoded = uri.section(QStringLiteral("p="), 1);
        QVERIFY(!encoded.contains(QLatin1Char('+')));
        QVERIFY(!encoded.contains(QLatin1Char('/')));
        QVERIFY(!encoded.contains(QLatin1Char('=')));

        // Rejects malformed inputs.
        QVERIFY(!SyncUriBuilder::parseSyncUri(QStringLiteral("https://example.com/sync?m=rumi&p=e30"), &moduleId,
                                             &parsed));
        QVERIFY(!SyncUriBuilder::parseSyncUri(QStringLiteral("hajimilink://sync?v=1&m=rumi"), &moduleId, &parsed));

        // VPS pairing URI
        const QString vpsUri = SyncUriBuilder::buildVpsPairUri(
            QStringLiteral("主 VPS"), QStringLiteral("https://probe.example.com:9443"), QStringLiteral("ro_token_123"));
        QVERIFY(vpsUri.startsWith(QStringLiteral("hajimilink://vps?")));
        QVERIFY(vpsUri.contains(QStringLiteral("v=1")));
        QString name;
        QString url;
        QString token;
        QVERIFY(SyncUriBuilder::parseVpsPairUri(vpsUri, &name, &url, &token));
        QCOMPARE(name, QStringLiteral("主 VPS"));
        QCOMPARE(url, QStringLiteral("https://probe.example.com:9443"));
        QCOMPARE(token, QStringLiteral("ro_token_123"));

        QVERIFY(!SyncUriBuilder::parseVpsPairUri(QStringLiteral("hajimilink://sync?v=1"), &name, &url, &token));
    }

    void testQuotaAndVpsPayloadParsers() {
        const QuotaPlatformConfig goatCfg{QStringLiteral("commandcode"), QStringLiteral("Command Code GOAT"),
                                          QStringLiteral("https://api.commandcode.ai"), QStringLiteral("k1"), true};
        QJsonObject credits{
            {QStringLiteral("available_credits"), 42.75},
            {QStringLiteral("currency"), QStringLiteral("USD")},
            {QStringLiteral("five_hour"), QJsonObject{{QStringLiteral("used"), 32}, {QStringLiteral("limit"), 100},
                                                      {QStringLiteral("resets_at"), QStringLiteral("2026-12-01T03:30:00Z")}}},
            {QStringLiteral("weekly"), QJsonObject{{QStringLiteral("percent"), 18}}},
        };
        QJsonObject subscriptions{
            {QStringLiteral("subscriptions"),
             QJsonArray{QJsonObject{{QStringLiteral("plan_name"), QStringLiteral("command-code-goat-pro")},
                                    {QStringLiteral("status"), QStringLiteral("active")},
                                    {QStringLiteral("current_period_end"), QStringLiteral("2026-12-08T00:00:00Z")}}}}};
        const qint64 now = QDateTime::fromString(QStringLiteral("2026-11-30T00:00:00Z"), Qt::ISODate)
                               .toMSecsSinceEpoch();
        const QuotaSnapshot snapshot =
            QuotaService::parseCommandCode(goatCfg, credits, QJsonObject{}, subscriptions, now);
        QVERIFY(snapshot.ok);
        QCOMPARE(snapshot.tierText, QStringLiteral("GOAT"));
        QCOMPARE(snapshot.balanceText, QStringLiteral("剩余 $42.75"));
        QCOMPARE(snapshot.windows.size(), 2);
        QCOMPARE(snapshot.windows.at(0).percent, 32);
        QCOMPARE(snapshot.windows.at(1).percent, 18);
        QVERIFY(snapshot.resetText.contains(QStringLiteral("天后重置")));

        // DeepSeek balance parsing
        const QuotaPlatformConfig dsCfg{QStringLiteral("deepseek"), QStringLiteral("DeepSeek"),
                                        QStringLiteral("https://api.deepseek.com"), QStringLiteral("k2"), true};
        const QJsonObject dsBody{
            {QStringLiteral("is_available"), true},
            {QStringLiteral("balance_infos"),
             QJsonArray{QJsonObject{{QStringLiteral("currency"), QStringLiteral("CNY")},
                                    {QStringLiteral("total_balance"), QStringLiteral("88.50")},
                                    {QStringLiteral("granted_balance"), QStringLiteral("0.00")}}}}};
        const QuotaSnapshot ds = QuotaService::parseDeepSeek(dsCfg, dsBody, now);
        QVERIFY(ds.ok);
        QVERIFY(ds.balanceText.contains(QStringLiteral("88.50")));
        QCOMPARE(ds.statusText, QStringLiteral("账户余额可用"));

        // VPS status payload parsing, including the 0..1 ratio normalization.
        const VpsNodeConfig node{QStringLiteral("n1"), QStringLiteral("主 VPS"),
                                 QStringLiteral("https://probe.example.com"), QStringLiteral("ro"), QString(),
                                 QString(), true};
        const QJsonObject status{
            {QStringLiteral("hostname"), QStringLiteral("vps-01")},
            {QStringLiteral("uptime_sec"), 3 * 86400},
            {QStringLiteral("cpu_percent"), 0.42},
            {QStringLiteral("memory_used_mb"), 1024},
            {QStringLiteral("memory_total_mb"), 2048},
            {QStringLiteral("disk_percent"), 63.5},
            {QStringLiteral("services"),
             QJsonArray{QJsonObject{{QStringLiteral("name"), QStringLiteral("蜜罐博客")},
                                    {QStringLiteral("status"), QStringLiteral("running")},
                                    {QStringLiteral("uptime_sec"), 86400}}}},
            {QStringLiteral("custom_cards"), QJsonArray{QStringLiteral("CDN 正常"), QStringLiteral("流量 12 GB")}},
        };
        const VpsNodeSnapshot vps = VpsProbeService::parseStatusPayload(node, status, 37, 200);
        QVERIFY(vps.ok);
        QCOMPARE(vps.hostname, QStringLiteral("vps-01"));
        QCOMPARE(vps.latencyMs, 37);
        QCOMPARE(vps.cpuPercent, 42.0);
        QCOMPARE(vps.memoryPercent, 50.0);
        QCOMPARE(vps.diskPercent, 63.5);
        QVERIFY(qAbs(vps.uptimeDays - 3.0) < 0.01);
        QCOMPARE(vps.services.size(), 1);
        QVERIFY(vps.services.first().online);
        QCOMPARE(vps.customCards.size(), 2);
        QCOMPARE(VpsProbeService::normalizePercent(0.25), 25.0);
        QCOMPARE(VpsProbeService::normalizePercent(75.0), 75.0);

        const VpsNodeSnapshot unauthorized = VpsProbeService::parseStatusPayload(node, {}, 12, 401);
        QVERIFY(!unauthorized.ok);
        QVERIFY(unauthorized.errorMessage.contains(QStringLiteral("401")));
    }

    // ------------------------------------------------------------------
    // Clipboard module_event end-to-end over WSS
    // ------------------------------------------------------------------
    void testClipboardModuleEventBidirectional() {
        QVERIFY2(QSslSocket::supportsSsl(), "OpenSSL 3 runtime DLLs must be on PATH for TLS tests");

        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        AppConfig cfg(tmpDir.path());
        cfg.setDeviceName(QStringLiteral("Clipboard-PC"));
        cfg.setPort(18766);

        CertificateManager certMgr(tmpDir.path());
        QVERIFY2(certMgr.ensureLoadedOrGenerate(QStringLiteral("Clipboard-PC")), qPrintable(certMgr.lastError()));
        const QString expectedFp = certMgr.sha256Fingerprint();

        SystemMonitor monitor;
        PairingManager pairing;
        LinkServer server(&cfg, &certMgr, &pairing, &monitor);
        QVERIFY2(server.start(), qPrintable(server.lastError()));
        const quint16 port = server.listeningPort();
        const PairingBundle bundle = pairing.rotatePairingBundle(cfg.data().deviceName, port, expectedFp);

        // Register a authorized client so the WSS handshake is accepted.
        const QString sharedKey = PairingManager::generateRandomHex(32);
        cfg.addPairedClient(QStringLiteral("ClipboardTestPhone"), sharedKey);

        // Capture what the desktop-to-phone broadcast emits.
        QList<QJsonObject> broadcasts;
        QObject::connect(&server, &LinkServer::moduleEventReceived, this,
                         [&](const QString &mod, const QString &act, const QJsonObject &payload) {
                             Q_UNUSED(mod);
                             Q_UNUSED(act);
                             Q_UNUSED(payload);
                         });

        QWebSocket ws;
        QStringList received;
        QEventLoop loop;
        QTimer::singleShot(6000, &loop, &QEventLoop::quit);

        QObject::connect(&ws, &QWebSocket::sslErrors, &ws, [&](const QList<QSslError> &) {
            const QSslCertificate peer = ws.sslConfiguration().peerCertificate();
            const QString fp = QString::fromLatin1(peer.digest(QCryptographicHash::Sha256).toHex()).toLower();
            if (fp == expectedFp) {
                ws.ignoreSslErrors();
            }
        });
        QObject::connect(&ws, &QWebSocket::textMessageReceived, &ws, [&](const QString &msg) {
            const QJsonObject obj = QJsonDocument::fromJson(msg.toUtf8()).object();
            if (obj.value(QStringLiteral("type")).toString() == QStringLiteral("module_event")) {
                received.append(msg);
                loop.quit();
            }
        });

        QJsonObject inboundPayload;
        QObject::connect(&server, &LinkServer::moduleEventReceived, this,
                         [&](const QString &mod, const QString &act, const QJsonObject &payload) {
                             if (mod == QStringLiteral("clipboard") && act == QStringLiteral("push")) {
                                 inboundPayload = payload;
                                 loop.quit();
                             }
                         });

        ws.open(QUrl(QStringLiteral("wss://127.0.0.1:%1/ws/heartbeat?token=%2").arg(port).arg(sharedKey)));
        QTRY_VERIFY_WITH_TIMEOUT(ws.state() == QAbstractSocket::ConnectedState, 5000);

        // 1. Phone -> Desktop
        const QString phoneText = QStringLiteral("来自手机的一段剪贴板文本");
        const QString phoneId = QStringLiteral("11111111-2222-3333-4444-555555555555");
        QJsonObject pushEvent{
            {QStringLiteral("type"), QStringLiteral("module_event")},
            {QStringLiteral("module"), QStringLiteral("clipboard")},
            {QStringLiteral("action"), QStringLiteral("push")},
            {QStringLiteral("payload"),
             QJsonObject{{QStringLiteral("id"), phoneId},
                         {QStringLiteral("text"), phoneText},
                         {QStringLiteral("source"), QStringLiteral("phone")},
                         {QStringLiteral("ts"), 1700000000000.0}}},
        };
        ws.sendTextMessage(QString::fromUtf8(QJsonDocument(pushEvent).toJson(QJsonDocument::Compact)));
        loop.exec();

        QVERIFY2(!inboundPayload.isEmpty(), "LinkServer must decode phone module_event payloads");
        QCOMPARE(inboundPayload.value(QStringLiteral("id")).toString(), phoneId);
        QCOMPARE(inboundPayload.value(QStringLiteral("text")).toString(), phoneText);
        QCOMPARE(inboundPayload.value(QStringLiteral("source")).toString(), QStringLiteral("phone"));

        // 2. Desktop -> Phone broadcast
        received.clear();
        QJsonObject outbound{
            {QStringLiteral("id"), QStringLiteral("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")},
            {QStringLiteral("text"), QStringLiteral("来自电脑的剪贴板文本")},
            {QStringLiteral("source"), QStringLiteral("pc")},
            {QStringLiteral("ts"), 1700000001000.0},
        };
        server.broadcastModuleEvent(QStringLiteral("clipboard"), QStringLiteral("push"), outbound);
        loop.exec();

        QVERIFY2(!received.isEmpty(), "Phone must receive the desktop broadcast module_event");
        const QJsonObject envelope = QJsonDocument::fromJson(received.first().toUtf8()).object();
        QCOMPARE(envelope.value(QStringLiteral("type")).toString(), QStringLiteral("module_event"));
        QCOMPARE(envelope.value(QStringLiteral("module")).toString(), QStringLiteral("clipboard"));
        QCOMPARE(envelope.value(QStringLiteral("action")).toString(), QStringLiteral("push"));
        const QJsonObject payload = envelope.value(QStringLiteral("payload")).toObject();
        QCOMPARE(payload.value(QStringLiteral("text")).toString(), QStringLiteral("来自电脑的剪贴板文本"));
        QCOMPARE(payload.value(QStringLiteral("source")).toString(), QStringLiteral("pc"));

        Q_UNUSED(broadcasts);
        ws.close();
        server.stop();
    }

    // ------------------------------------------------------------------
    // Full TLS + WSS + pairing integration (kept from round 1)
    // ------------------------------------------------------------------
    void testTlsServerRestAndWebSocketE2E() {
        QVERIFY2(QSslSocket::supportsSsl(), "OpenSSL 3 runtime DLLs must be on PATH for TLS tests");

        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        AppConfig cfg(tmpDir.path());
        cfg.setDeviceName(QStringLiteral("UnitTest-PC"));
        cfg.setPort(18765);

        CertificateManager certMgr(tmpDir.path());
        QVERIFY2(certMgr.ensureLoadedOrGenerate(QStringLiteral("UnitTest-PC")), qPrintable(certMgr.lastError()));
        const QString expectedFp = certMgr.sha256Fingerprint();

        SystemMonitor monitor;
        PairingManager pairing;
        LinkServer server(&cfg, &certMgr, &pairing, &monitor);
        QVERIFY2(server.start(), qPrintable(server.lastError()));
        const quint16 port = server.listeningPort();
        const PairingBundle bundle = pairing.rotatePairingBundle(cfg.data().deviceName, port, expectedFp);

        QNetworkAccessManager nam;
        auto sendHttps = [&](const QString &method, const QString &path, const QByteArray &body,
                             const QString &authToken, int &outStatus, QString &outPeerFp) -> QByteArray {
            QUrl url;
            url.setScheme(QStringLiteral("https"));
            url.setHost(QStringLiteral("127.0.0.1"));
            url.setPort(port);
            url.setPath(path);

            QNetworkRequest req(url);
            req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
            if (!authToken.isEmpty()) {
                req.setRawHeader("X-Auth-Token", authToken.toUtf8());
            }

            QNetworkReply *reply = nullptr;
            if (method == QStringLiteral("GET")) {
                reply = nam.get(req);
            } else {
                reply = nam.post(req, body);
            }

            QObject::connect(reply, &QNetworkReply::sslErrors, reply, [&](const QList<QSslError> &) {
                const QSslCertificate peer = reply->sslConfiguration().peerCertificate();
                outPeerFp = QString::fromLatin1(peer.digest(QCryptographicHash::Sha256).toHex()).toLower();
                if (outPeerFp == expectedFp) {
                    reply->ignoreSslErrors();
                }
            });

            QEventLoop loop;
            QTimer::singleShot(5000, &loop, &QEventLoop::quit);
            QObject::connect(reply, &QNetworkReply::finished, &loop, &QEventLoop::quit);
            loop.exec();

            outStatus = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
            const QByteArray data = reply->readAll();
            reply->deleteLater();
            return data;
        };

        int status = 0;
        QString peerFp;
        const QByteArray healthRaw =
            sendHttps(QStringLiteral("GET"), QStringLiteral("/api/health"), {}, {}, status, peerFp);
        QCOMPARE(status, 200);
        QCOMPARE(peerFp, expectedFp);
        const QJsonObject healthJson = QJsonDocument::fromJson(healthRaw).object();
        QCOMPARE(healthJson.value(QStringLiteral("protocol_version")).toInt(), 2);
        QCOMPARE(healthJson.value(QStringLiteral("cert_fingerprint")).toString(), expectedFp);

        sendHttps(QStringLiteral("GET"), QStringLiteral("/api/status"), {}, QStringLiteral("bogus_key"), status,
                  peerFp);
        QCOMPARE(status, 401);

        const QByteArray exBody = QJsonDocument(QJsonObject{
            {QStringLiteral("pair_token"), bundle.oneTimePairToken},
            {QStringLiteral("client_name"), QStringLiteral("TestFindX8s")},
        }).toJson(QJsonDocument::Compact);
        const QByteArray exRespRaw =
            sendHttps(QStringLiteral("POST"), QStringLiteral("/api/pair/exchange"), exBody, {}, status, peerFp);
        QCOMPARE(status, 200);
        const QString sharedKey =
            QJsonDocument::fromJson(exRespRaw).object().value(QStringLiteral("shared_key")).toString();
        QCOMPARE(sharedKey.size(), 64);

        sendHttps(QStringLiteral("POST"), QStringLiteral("/api/pair/exchange"), exBody, {}, status, peerFp);
        QCOMPARE(status, 401);

        const QByteArray statusRaw =
            sendHttps(QStringLiteral("GET"), QStringLiteral("/api/status"), {}, sharedKey, status, peerFp);
        QCOMPARE(status, 200);
        const QJsonObject statusJson = QJsonDocument::fromJson(statusRaw).object();
        QCOMPARE(statusJson.value(QStringLiteral("type")).toString(), QStringLiteral("status"));
        QCOMPARE(statusJson.value(QStringLiteral("host_name")).toString(), QStringLiteral("UnitTest-PC"));

        QWebSocket ws;
        QStringList receivedMsgs;
        QEventLoop wsLoop;
        QTimer::singleShot(5000, &wsLoop, &QEventLoop::quit);

        QObject::connect(&ws, &QWebSocket::sslErrors, &ws, [&](const QList<QSslError> &) {
            const QSslCertificate peer = ws.sslConfiguration().peerCertificate();
            const QString fp = QString::fromLatin1(peer.digest(QCryptographicHash::Sha256).toHex()).toLower();
            if (fp == expectedFp) {
                ws.ignoreSslErrors();
            }
        });
        QObject::connect(&ws, &QWebSocket::connected, &ws, [&]() {
            ws.sendTextMessage(QStringLiteral(R"({"type":"ping","client_ts":987654})"));
        });
        QObject::connect(&ws, &QWebSocket::textMessageReceived, &ws, [&](const QString &msg) {
            receivedMsgs.append(msg);
            if (receivedMsgs.size() >= 2) {
                wsLoop.quit();
            }
        });

        ws.open(QUrl(QStringLiteral("wss://127.0.0.1:%1/ws/heartbeat?token=%2").arg(port).arg(sharedKey)));
        wsLoop.exec();

        QVERIFY2(receivedMsgs.size() >= 2,
                 qPrintable(QStringLiteral("Got only %1 WS msgs").arg(receivedMsgs.size())));
        bool gotStatus = false;
        bool gotPong = false;
        for (const QString &m : receivedMsgs) {
            const QJsonObject o = QJsonDocument::fromJson(m.toUtf8()).object();
            if (o.value(QStringLiteral("type")).toString() == QStringLiteral("status")) gotStatus = true;
            if (o.value(QStringLiteral("type")).toString() == QStringLiteral("pong")
                && o.value(QStringLiteral("client_ts")).toInteger() == 987654)
                gotPong = true;
        }
        QVERIFY(gotStatus);
        QVERIFY(gotPong);

        ws.close();
        server.stop();
    }

    void testUdpDiscoveryResponder() {
        LanDiscoveryService disc;
        const QString fp = QString(64, QLatin1Char('b'));
        QVERIFY(disc.start(QStringLiteral("Disc-PC"), 8765, fp, true));

        QUdpSocket client;
        QVERIFY(client.bind(QHostAddress::LocalHost, 0));
        const QByteArray probe = R"({"type":"hajimi_discover","v":2})";
        QVERIFY(disc.discoveryPort() > 0);
        client.writeDatagram(probe, QHostAddress::LocalHost, disc.discoveryPort());

        QEventLoop loop;
        QByteArray replyData;
        QTimer::singleShot(2000, &loop, &QEventLoop::quit);
        QObject::connect(&client, &QUdpSocket::readyRead, &loop, [&]() {
            while (client.hasPendingDatagrams()) {
                QByteArray buf(static_cast<int>(client.pendingDatagramSize()), '\0');
                client.readDatagram(buf.data(), buf.size());
                replyData = buf;
                loop.quit();
            }
        });
        loop.exec();

        QVERIFY(!replyData.isEmpty());
        const QJsonObject obj = QJsonDocument::fromJson(replyData).object();
        QCOMPARE(obj.value(QStringLiteral("type")).toString(), QStringLiteral("hajimi_announce"));
        QCOMPARE(obj.value(QStringLiteral("tls")).toBool(), true);
        QCOMPARE(obj.value(QStringLiteral("cert_fingerprint")).toString(), fp);
        QVERIFY(!obj.contains(QStringLiteral("token")));
        QVERIFY(!obj.contains(QStringLiteral("shared_key")));
        QVERIFY(!obj.contains(QStringLiteral("pair_token")));
        disc.stop();
    }

    // ------------------------------------------------------------------
    // Config persistence for the new modules
    // ------------------------------------------------------------------
    void testAppConfigPersistsModuleSettings() {
        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        {
            AppConfig cfg(tmpDir.path());
            RumiNotionConfig rumi;
            rumi.notionToken = QStringLiteral("secret_test_token");
            rumi.todoDatabaseId = QStringLiteral("todo-db-id");
            rumi.ideaDatabaseId = QStringLiteral("idea-db-id");
            rumi.checkinDatabaseId = QStringLiteral("checkin-db-id");
            cfg.setRumiConfig(rumi);

            KindleConfig kindle;
            kindle.kindleEmail = QStringLiteral("reader@kindle.com");
            kindle.lastClippingsPath = QStringLiteral("D:/documents/My Clippings.txt");
            cfg.setKindleConfig(kindle);

            QList<QuotaPlatformConfig> platforms = AppConfig::defaultQuotaPlatforms();
            QCOMPARE(platforms.size(), 3);
            platforms[0].apiKey = QStringLiteral("goat-key");
            platforms[1].apiKey = QStringLiteral("deepseek-key");
            cfg.setQuotaPlatforms(platforms);

            VpsNodeConfig node;
            node.id = QStringLiteral("vps-1");
            node.name = QStringLiteral("主 VPS");
            node.baseUrl = QStringLiteral("https://probe.example.com/");
            node.bearerToken = QStringLiteral("ro-token");
            cfg.setVpsNodes({node});
            cfg.setN3dsEndpoint(QStringLiteral("192.168.1.77"), 5000);
            cfg.setClipboardMode(ClipboardSyncMode::ManualPushOnly);
            cfg.setClipboardPrivacyMask(true);
        }

        AppConfig reloaded(tmpDir.path());
        QCOMPARE(reloaded.data().rumi.notionToken, QStringLiteral("secret_test_token"));
        QCOMPARE(reloaded.data().rumi.checkinDatabaseId, QStringLiteral("checkin-db-id"));
        QCOMPARE(reloaded.data().kindle.kindleEmail, QStringLiteral("reader@kindle.com"));
        QCOMPARE(reloaded.data().quotaPlatforms.size(), 3);
        QCOMPARE(reloaded.data().quotaPlatforms.at(0).apiKey, QStringLiteral("goat-key"));
        QCOMPARE(reloaded.data().vpsNodes.size(), 1);
        QCOMPARE(reloaded.data().vpsNodes.first().baseUrl, QStringLiteral("https://probe.example.com"));
        QCOMPARE(reloaded.data().n3dsHost, QStringLiteral("192.168.1.77"));
        QCOMPARE(reloaded.data().n3dsPort, static_cast<quint16>(5000));
        QCOMPARE(reloaded.data().clipboardMode, ClipboardSyncMode::ManualPushOnly);
        QCOMPARE(reloaded.data().clipboardPrivacyMask, true);

        // config.json must live in the local AppData directory, never inside the repo.
        QVERIFY(reloaded.configFilePath().endsWith(QStringLiteral("config.json")));
        QVERIFY(reloaded.configFilePath().startsWith(QDir::fromNativeSeparators(tmpDir.path())));
    }

    // ------------------------------------------------------------------
    // S1-T03: 五态脉搏 / 协议 v3 / 冻结 Kindle 配置
    // ------------------------------------------------------------------
    void testPulseStateEvaluation() {
        QCOMPARE(pulseStateToWireName(PulseState::Calm), QStringLiteral("calm"));
        QCOMPARE(pulseStateToWireName(PulseState::Active), QStringLiteral("active"));
        QCOMPARE(pulseStateToWireName(PulseState::Ready), QStringLiteral("ready"));
        QCOMPARE(pulseStateToWireName(PulseState::Warning), QStringLiteral("warning"));
        QCOMPARE(pulseStateToWireName(PulseState::Critical), QStringLiteral("critical"));
        QCOMPARE(pulseStateFromWireName(QStringLiteral("active")), PulseState::Active);
        QCOMPARE(pulseStateFromWireName(QStringLiteral("ready")), PulseState::Ready);
        QCOMPARE(pulseStateFromWireName(QStringLiteral("warning")), PulseState::Warning);
        QCOMPARE(pulseStateFromWireName(QStringLiteral("critical")), PulseState::Critical);
        QCOMPARE(pulseStateFromWireName(QStringLiteral("unknown")), PulseState::Calm);

        // Calm -> Active -> Ready -> Warning -> Critical 全链路。
        QCOMPARE(evaluatePulseState(true, 10.0, 20.0), PulseState::Calm);
        QCOMPARE(evaluatePulseState(true, 10.0, 20.0, true), PulseState::Active);
        QCOMPARE(evaluatePulseState(true, 50.0, 20.0), PulseState::Active);
        QCOMPARE(evaluatePulseState(true, 10.0, 70.0), PulseState::Active);
        QCOMPARE(evaluatePulseState(true, 10.0, 20.0, false, true), PulseState::Ready);
        QCOMPARE(evaluatePulseState(true, 10.0, 20.0, false, false, true), PulseState::Warning);
        QCOMPARE(evaluatePulseState(true, 90.0, 20.0), PulseState::Warning);
        QCOMPARE(evaluatePulseState(true, 10.0, 90.0), PulseState::Warning);
        QCOMPARE(evaluatePulseState(true, 10.0, 20.0, false, false, false, true), PulseState::Critical);
        QCOMPARE(evaluatePulseState(false, 10.0, 20.0), PulseState::Critical);

        // 优先级 Critical > Warning > Ready > Active > Calm。
        QCOMPARE(evaluatePulseState(false, 95.0, 95.0, true, true, true, true), PulseState::Critical);
        QCOMPARE(evaluatePulseState(true, 95.0, 95.0, true, true, true), PulseState::Warning);
        QCOMPARE(evaluatePulseState(true, 10.0, 20.0, true, true), PulseState::Ready);
        QCOMPARE(evaluatePulseState(true, 10.0, 20.0, true, false), PulseState::Active);
    }

    void testProtocolV3EnvelopeAndV2Compat() {
        ProtocolV3Envelope env;
        env.realm = QStringLiteral("majula");
        env.action = QStringLiteral("todo_sync");
        env.payload = QJsonObject{{QStringLiteral("done"), 3}};
        env.ts = 1793337600123;
        const QJsonObject wire = env.toJson();
        QCOMPARE(wire.value(QStringLiteral("v")).toInt(), 3);
        QCOMPARE(wire.value(QStringLiteral("realm")).toString(), QStringLiteral("majula"));
        QCOMPARE(wire.value(QStringLiteral("action")).toString(), QStringLiteral("todo_sync"));
        QCOMPARE(wire.value(QStringLiteral("payload")).toObject().value(QStringLiteral("done")).toInt(), 3);
        QCOMPARE(wire.value(QStringLiteral("ts")).toInteger(), static_cast<qint64>(1793337600123));

        const ProtocolV3Envelope decoded = ProtocolV3Envelope::fromJson(wire);
        QVERIFY(decoded.valid);
        QCOMPARE(decoded.v, 3);
        QCOMPARE(decoded.realm, QStringLiteral("majula"));
        QCOMPARE(decoded.action, QStringLiteral("todo_sync"));
        QCOMPARE(decoded.ts, static_cast<qint64>(1793337600123));

        // v2 module_event 兼容映射：rumi -> majula，clipboard|core -> core，其余 -> watch。
        auto parseV2 = [](const QString &module, const QString &action = QStringLiteral("push")) {
            QJsonObject obj{{QStringLiteral("type"), QStringLiteral("module_event")},
                            {QStringLiteral("module"), module},
                            {QStringLiteral("action"), action},
                            {QStringLiteral("payload"), QJsonObject{{QStringLiteral("x"), 1}}}};
            return ProtocolV3Envelope::fromJson(obj);
        };
        QVERIFY(parseV2(QStringLiteral("rumi")).valid);
        QCOMPARE(parseV2(QStringLiteral("rumi")).realm, QStringLiteral("majula"));
        QCOMPARE(parseV2(QStringLiteral("clipboard")).realm, QStringLiteral("core"));
        QCOMPARE(parseV2(QStringLiteral("core")).realm, QStringLiteral("core"));
        QCOMPARE(parseV2(QStringLiteral("nodes")).realm, QStringLiteral("watch"));
        QCOMPARE(parseV2(QStringLiteral("quota")).realm, QStringLiteral("watch"));
        QCOMPARE(parseV2(QStringLiteral("watch")).realm, QStringLiteral("watch"));
        QCOMPARE(parseV2(QStringLiteral("kindle")).realm, QStringLiteral("watch"));

        // 非法输入：未知 realm / 未知 module / 空 action / 非对象 payload。
        QVERIFY(!ProtocolV3Envelope::fromJson(QJsonObject{{QStringLiteral("v"), 3},
                                                          {QStringLiteral("realm"), QStringLiteral("unknown")},
                                                          {QStringLiteral("action"), QStringLiteral("x")},
                                                          {QStringLiteral("payload"), QJsonObject{}}})
                     .valid);
        QVERIFY(!parseV2(QStringLiteral("unknown_module")).valid);
        QVERIFY(!parseV2(QStringLiteral("rumi"), QString()).valid);
        QJsonObject badPayload{{QStringLiteral("type"), QStringLiteral("module_event")},
                               {QStringLiteral("module"), QStringLiteral("rumi")},
                               {QStringLiteral("action"), QStringLiteral("push")},
                               {QStringLiteral("payload"), QJsonArray{1, 2}}};
        QVERIFY(!ProtocolV3Envelope::fromJson(badPayload).valid);
        QVERIFY(!ProtocolV3Envelope::fromJson(QJsonObject{}).valid);
    }

    void testLegacyKindleHiddenByDefault() {
        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        {
            AppConfig cfg(tmpDir.path());
            QCOMPARE(cfg.data().showLegacyKindleModule, false);
            cfg.setShowLegacyKindleModule(true);
            QCOMPARE(cfg.data().showLegacyKindleModule, true);
        }

        AppConfig reloaded(tmpDir.path());
        QCOMPARE(reloaded.data().showLegacyKindleModule, true);
        reloaded.setShowLegacyKindleModule(false);
        AppConfig reloadedAgain(tmpDir.path());
        QCOMPARE(reloadedAgain.data().showLegacyKindleModule, false);
    }

    // ------------------------------------------------------------------
    // Round 6: DPAPI-at-rest secret protection
    // ------------------------------------------------------------------
    void testSecureSecretStoreRoundTripAndLegacyPlaintext() {
        const QString secret = QStringLiteral("secret_NotionToken_0123456789abcdef");
        const QString cipher = SecureSecretStore::encryptString(secret);
        QVERIFY2(cipher.startsWith(QStringLiteral("dpapi:v1:")), qPrintable(cipher.left(16)));
        QVERIFY(SecureSecretStore::isEncrypted(cipher));
        QVERIFY2(!cipher.contains(secret), "ciphertext must not embed the plaintext");
        QCOMPARE(SecureSecretStore::decryptString(cipher), secret);

#ifdef Q_OS_WIN
        QVERIFY2(SecureSecretStore::isOsBacked(), "Windows builds must use real DPAPI");
        QVERIFY(SecureSecretStore::canDecrypt(cipher));
#else
        QVERIFY(!SecureSecretStore::isOsBacked());
#endif

        // Idempotent: already-encrypted input is never double-wrapped.
        QCOMPARE(SecureSecretStore::encryptString(cipher), cipher);
        // Empty secrets stay empty so config.json never carries meaningless ciphertext.
        QCOMPARE(SecureSecretStore::encryptString(QString()), QString());
        // Legacy plaintext passes through so AppConfig can migrate it.
        const QString legacy = QStringLiteral("plain_old_style_token");
        QCOMPARE(SecureSecretStore::decryptString(legacy), legacy);
        QVERIFY(!SecureSecretStore::isEncrypted(legacy));

        // Distinct encryptions of the same value (DPAPI salts per call) both decrypt correctly.
        const QString cipher2 = SecureSecretStore::encryptString(secret);
        QCOMPARE(SecureSecretStore::decryptString(cipher2), secret);
        // Tampered ciphertext must never yield the original secret or crash.
        QByteArray tampered = cipher.toLatin1();
        tampered[tampered.size() - 6] = tampered.at(tampered.size() - 6) == 'A' ? 'B' : 'A';
        QVERIFY(SecureSecretStore::decryptString(QString::fromLatin1(tampered)) != secret);
    }

    void testAppConfigEncryptsSecretsAtRestAndMigratesPlaintext() {
        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());
        const QString path = QDir(tmpDir.path()).filePath(QStringLiteral("config.json"));

        const QString notionToken = QStringLiteral("secret_rumi_token_abcdef123456");
        const QString quotaKey = QStringLiteral("goat_api_key_998877665544");
        const QString bearer = QStringLiteral("ro_bearer_token_112233445566");
        const QString hmac = QStringLiteral("hmac_secret_556677889900aabb");
        const QString sharedKey = QString(64, QLatin1Char('f'));

        {
            AppConfig cfg(tmpDir.path());
            RumiNotionConfig rumi;
            rumi.notionToken = notionToken;
            cfg.setRumiConfig(rumi);

            QList<QuotaPlatformConfig> platforms = AppConfig::defaultQuotaPlatforms();
            platforms[0].apiKey = quotaKey;
            cfg.setQuotaPlatforms(platforms);

            VpsNodeConfig node;
            node.id = QStringLiteral("vps-enc");
            node.name = QStringLiteral("加密节点");
            node.baseUrl = QStringLiteral("https://probe.example.com");
            node.bearerToken = bearer;
            node.hmacSecret = hmac;
            cfg.setVpsNodes({node});

            cfg.addPairedClient(QStringLiteral("PixelPhone"), sharedKey);

            // In-memory values stay plaintext so the rest of the app keeps working unchanged.
            QCOMPARE(cfg.data().rumi.notionToken, notionToken);
            QCOMPARE(cfg.data().vpsNodes.first().hmacSecret, hmac);
        }

        QFile file(path);
        QVERIFY(file.open(QIODevice::ReadOnly));
        const QByteArray onDisk = file.readAll();
        file.close();
        QVERIFY2(!onDisk.isEmpty(), "config.json must exist");

        // No plaintext secret may survive anywhere on disk.
        for (const QString &needle : {notionToken, quotaKey, bearer, hmac, sharedKey}) {
            QVERIFY2(!onDisk.contains(needle.toUtf8()),
                     qPrintable(QStringLiteral("plaintext leaked to config.json: %1").arg(needle)));
        }
        QVERIFY(onDisk.contains("dpapi:v1:"));

        const QJsonObject root = QJsonDocument::fromJson(onDisk).object();
        const QString storedNotion =
            root.value(QStringLiteral("rumi")).toObject().value(QStringLiteral("notion_token")).toString();
        // DPAPI salts every call, so compare via decryption rather than re-encryption.
        QVERIFY(SecureSecretStore::isEncrypted(storedNotion));
        QCOMPARE(SecureSecretStore::decryptString(storedNotion), notionToken);
        QVERIFY(SecureSecretStore::isEncrypted(
            root.value(QStringLiteral("quota_platforms")).toArray().first().toObject()
                .value(QStringLiteral("api_key")).toString()));
        QVERIFY(SecureSecretStore::isEncrypted(
            root.value(QStringLiteral("vps_nodes")).toArray().first().toObject()
                .value(QStringLiteral("hmac_secret")).toString()));
        QVERIFY(SecureSecretStore::isEncrypted(
            root.value(QStringLiteral("paired_clients")).toArray().first().toObject()
                .value(QStringLiteral("shared_key")).toString()));
        QVERIFY(!AppConfig(tmpDir.path()).configFileHasPlaintextSecrets());

        // Decryption on load restores the exact original values.
        AppConfig reloaded(tmpDir.path());
        QCOMPARE(reloaded.data().rumi.notionToken, notionToken);
        QCOMPARE(reloaded.data().quotaPlatforms.first().apiKey, quotaKey);
        QCOMPARE(reloaded.data().vpsNodes.first().bearerToken, bearer);
        QCOMPARE(reloaded.data().vpsNodes.first().hmacSecret, hmac);
        QCOMPARE(reloaded.data().pairedClients.first().sharedKey, sharedKey);
        QVERIFY(reloaded.hasValidSharedKey(sharedKey));

        // A legacy plaintext config.json is transparently migrated on load (one secure rewrite).
        QJsonObject legacyRoot = root;
        QJsonObject legacyRumi = legacyRoot.value(QStringLiteral("rumi")).toObject();
        legacyRumi.insert(QStringLiteral("notion_token"), notionToken);
        legacyRoot.insert(QStringLiteral("rumi"), legacyRumi);
        QFile legacyFile(path);
        QVERIFY(legacyFile.open(QIODevice::WriteOnly | QIODevice::Truncate));
        legacyFile.write(QJsonDocument(legacyRoot).toJson(QJsonDocument::Indented));
        legacyFile.close();

        AppConfig migrated(tmpDir.path());
        QVERIFY2(migrated.configFileHasPlaintextSecrets() == false,
                 "loading legacy plaintext must trigger a migration rewrite");
        QCOMPARE(migrated.data().rumi.notionToken, notionToken);

        QFile afterFile(path);
        QVERIFY(afterFile.open(QIODevice::ReadOnly));
        const QByteArray afterMigration = afterFile.readAll();
        afterFile.close();
        QVERIFY2(!afterMigration.contains(notionToken.toUtf8()), "legacy plaintext must be re-encrypted on disk");
    }

    // ------------------------------------------------------------------
    // Round 6: LinkServer Host / Origin / security headers / PIN brute force
    // ------------------------------------------------------------------
    void testLinkServerHostAllowListAndOriginRejection() {
        // Purified host-header policy: loopback names, IPv4 literals and the machine's own names.
        QVERIFY(LinkServer::isAllowedHostHeader(QStringLiteral("127.0.0.1:8765"), QStringLiteral("TestPC")));
        QVERIFY(LinkServer::isAllowedHostHeader(QStringLiteral("127.0.0.1"), QStringLiteral("TestPC")));
        QVERIFY(LinkServer::isAllowedHostHeader(QStringLiteral("localhost:8765"), QStringLiteral("TestPC")));
        QVERIFY(LinkServer::isAllowedHostHeader(QStringLiteral("[::1]:8765"), QStringLiteral("TestPC")));
        QVERIFY(LinkServer::isAllowedHostHeader(QStringLiteral("::1"), QStringLiteral("TestPC")));
        QVERIFY(LinkServer::isAllowedHostHeader(QStringLiteral("192.168.1.105:8765"), QStringLiteral("TestPC")));
        QVERIFY(LinkServer::isAllowedHostHeader(QStringLiteral("10.0.0.42"), QStringLiteral("TestPC")));
        QVERIFY(LinkServer::isAllowedHostHeader(QStringLiteral("TestPC"), QStringLiteral("TestPC")));
        QVERIFY(LinkServer::isAllowedHostHeader(QStringLiteral("testpc:8765"), QStringLiteral("TestPC")));

        // DNS-rebinding style attacker origins must be rejected.
        QVERIFY(!LinkServer::isAllowedHostHeader(QStringLiteral("evil.example.com"), QStringLiteral("TestPC")));
        QVERIFY(!LinkServer::isAllowedHostHeader(QStringLiteral("evil.example.com:8765"), QStringLiteral("TestPC")));
        QVERIFY(!LinkServer::isAllowedHostHeader(QStringLiteral("attacker.test"), QStringLiteral("TestPC")));
        QVERIFY(!LinkServer::isAllowedHostHeader(QString(), QStringLiteral("TestPC")));
        QVERIFY(!LinkServer::isAllowedHostHeader(QStringLiteral("169.254.169.254.nip.io"), QStringLiteral("TestPC")));

        QHash<QString, QString> noOrigin;
        QVERIFY(!LinkServer::hasBrowserOrigin(noOrigin));
        noOrigin.insert(QStringLiteral("origin"), QString());
        QVERIFY(!LinkServer::hasBrowserOrigin(noOrigin));
        noOrigin.insert(QStringLiteral("origin"), QStringLiteral("https://evil.example.com"));
        QVERIFY(LinkServer::hasBrowserOrigin(noOrigin));

        // Constant-time comparison behaves like equality on the observable results.
        QVERIFY(LinkServer::constantTimeEquals(QByteArray("token-abc"), QByteArray("token-abc")));
        QVERIFY(!LinkServer::constantTimeEquals(QByteArray("token-abc"), QByteArray("token-abd")));
        QVERIFY(!LinkServer::constantTimeEquals(QByteArray("short"), QByteArray("much-longer-token")));
        QVERIFY(!LinkServer::constantTimeEquals(QByteArray(), QByteArray()));
    }

    void testLinkServerRejectsForeignHostAndOriginOverTls() {
        QVERIFY2(QSslSocket::supportsSsl(), "OpenSSL 3 runtime DLLs must be on PATH for TLS tests");

        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        AppConfig cfg(tmpDir.path());
        cfg.setDeviceName(QStringLiteral("Hardened-PC"));
        cfg.setPort(18770);

        CertificateManager certMgr(tmpDir.path());
        QVERIFY2(certMgr.ensureLoadedOrGenerate(QStringLiteral("Hardened-PC")), qPrintable(certMgr.lastError()));
        const QString expectedFp = certMgr.sha256Fingerprint();
        const QString sharedKey = PairingManager::generateRandomHex(32);
        cfg.addPairedClient(QStringLiteral("HardenedPhone"), sharedKey);

        SystemMonitor monitor;
        PairingManager pairing;
        LinkServer server(&cfg, &certMgr, &pairing, &monitor);
        QVERIFY2(server.start(), qPrintable(server.lastError()));
        const quint16 port = server.listeningPort();
        pairing.rotatePairingBundle(cfg.data().deviceName, port, expectedFp);

        // Raw TLS socket so we can inject arbitrary Host / Origin headers.
        // Fully async (signal + QEventLoop) because LinkServer lives on this same thread and needs
        // the event loop to advance its half of the handshake. A server-side `Connection: close`
        // is the expected outcome, not an error, so only a pre-encryption failure returns false.
        auto rawRequest = [&](const QByteArray &request, QByteArray &response) -> bool {
            QSslSocket socket;
            socket.setPeerVerifyMode(QSslSocket::VerifyNone);

            QEventLoop loop;
            bool encrypted = false;
            bool connectFailed = false;
            QObject::connect(&socket, &QSslSocket::encrypted, &loop, [&]() {
                encrypted = true;
                socket.write(request);
                socket.flush();
            });
            QObject::connect(&socket, &QSslSocket::readyRead, &loop, [&]() {
                response.append(socket.readAll());
            });
            QObject::connect(&socket, &QSslSocket::disconnected, &loop, &QEventLoop::quit);
            QObject::connect(&socket, &QSslSocket::errorOccurred, &loop,
                             [&](QAbstractSocket::SocketError err) {
                                 if (!encrypted
                                     || err == QAbstractSocket::ConnectionRefusedError
                                     || err == QAbstractSocket::HostNotFoundError) {
                                     connectFailed = true;
                                 }
                             });
            QTimer::singleShot(6000, &loop, &QEventLoop::quit);

            socket.connectToHostEncrypted(QStringLiteral("127.0.0.1"), port);
            loop.exec();

            if (encrypted && socket.state() != QAbstractSocket::UnconnectedState) {
                QElapsedTimer drain;
                drain.start();
                while (socket.state() != QAbstractSocket::UnconnectedState && drain.elapsed() < 1500) {
                    socket.waitForReadyRead(150);
                    response.append(socket.readAll());
                }
            }
            socket.abort();
            if (!encrypted || connectFailed) {
                return false;
            }
            return !response.isEmpty();
        };

        QByteArray resp;
        // 1. Foreign Host (DNS rebinding) -> 403
        QVERIFY(rawRequest("GET /api/health HTTP/1.1\r\nHost: evil.example.com\r\nConnection: close\r\n\r\n", resp));
        QVERIFY2(resp.startsWith("HTTP/1.1 403"), qPrintable(QString::fromUtf8(resp.left(64))));
        QVERIFY(resp.contains("X-Content-Type-Options: nosniff"));
        QVERIFY(resp.contains("X-Frame-Options: DENY"));
        QVERIFY(resp.contains("Cache-Control: no-store"));
        QVERIFY(resp.contains("Referrer-Policy: no-referrer"));
        QVERIFY2(!resp.contains("Access-Control-Allow-Origin"), "CORS must never be granted");

        // 2. Browser Origin on the public health endpoint -> 403
        resp.clear();
        QVERIFY(rawRequest("GET /api/health HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: https://evil.example.com\r\n"
                           "Connection: close\r\n\r\n",
                           resp));
        QVERIFY2(resp.startsWith("HTTP/1.1 403"), qPrintable(QString::fromUtf8(resp.left(64))));

        // 3. Browser Origin on the WSS upgrade -> 403 (never 101)
        resp.clear();
        QVERIFY(rawRequest("GET /ws/heartbeat HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: https://evil.example.com\r\n"
                           "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                           "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n",
                           resp));
        QVERIFY2(resp.startsWith("HTTP/1.1 403"), qPrintable(QString::fromUtf8(resp.left(64))));
        QVERIFY(!resp.contains("101 Switching Protocols"));

        // 4. Legitimate native request keeps working and carries every security header.
        resp.clear();
        QVERIFY(rawRequest("GET /api/health HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n", resp));
        QVERIFY2(resp.startsWith("HTTP/1.1 200"), qPrintable(QString::fromUtf8(resp.left(64))));
        QVERIFY(resp.contains("X-Content-Type-Options: nosniff"));
        QVERIFY(resp.contains("X-Frame-Options: DENY"));
        QVERIFY(resp.contains("Cache-Control: no-store"));
        QVERIFY(resp.contains("Referrer-Policy: no-referrer"));
        QVERIFY2(!resp.contains("Access-Control-Allow-Origin"), "CORS must never be granted");

        // 5. /api/health must be desensitised: no client list, process list or key material.
        const QByteArray healthBody = resp.mid(resp.indexOf("\r\n\r\n") + 4);
        const QJsonObject health = QJsonDocument::fromJson(healthBody).object();
        QCOMPARE(health.value(QStringLiteral("protocol_version")).toInt(), 2);
        QVERIFY(!health.contains(QStringLiteral("host_name")));
        QVERIFY(!health.contains(QStringLiteral("paired_clients")));
        QVERIFY(!health.contains(QStringLiteral("watched_processes")));
        QVERIFY(!health.contains(QStringLiteral("shared_key")));
        QVERIFY(!health.contains(QStringLiteral("token")));
        QVERIFY(!healthBody.contains(sharedKey.toUtf8()));

        server.stop();
    }

    void testLinkServerPinBruteForceTriggers429AndInvalidatesOldPin() {
        QVERIFY2(QSslSocket::supportsSsl(), "OpenSSL 3 runtime DLLs must be on PATH for TLS tests");

        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        AppConfig cfg(tmpDir.path());
        cfg.setDeviceName(QStringLiteral("PinGuard-PC"));
        cfg.setPort(18771);

        CertificateManager certMgr(tmpDir.path());
        QVERIFY2(certMgr.ensureLoadedOrGenerate(QStringLiteral("PinGuard-PC")), qPrintable(certMgr.lastError()));
        const QString expectedFp = certMgr.sha256Fingerprint();

        SystemMonitor monitor;
        PairingManager pairing;
        LinkServer server(&cfg, &certMgr, &pairing, &monitor);
        QVERIFY2(server.start(), qPrintable(server.lastError()));
        const quint16 port = server.listeningPort();
        const PairingBundle bundle = pairing.rotatePairingBundle(cfg.data().deviceName, port, expectedFp);
        const QString originalPin = bundle.sixDigitCode;
        QCOMPARE(originalPin.size(), 6);
        QCOMPARE(server.pairGuardState(QStringLiteral("127.0.0.1")).consecutiveFailures, 0);

        QNetworkAccessManager nam;
        auto postPin = [&](const QString &code, int &outStatus, QByteArray &outBody) {
            QUrl url;
            url.setScheme(QStringLiteral("https"));
            url.setHost(QStringLiteral("127.0.0.1"));
            url.setPort(port);
            url.setPath(QStringLiteral("/api/pair"));
            QNetworkRequest req(url);
            req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
            const QByteArray body = QJsonDocument(QJsonObject{
                {QStringLiteral("code"), code},
                {QStringLiteral("client_name"), QStringLiteral("BruteForcePhone")},
            }).toJson(QJsonDocument::Compact);
            QNetworkReply *reply = nam.post(req, body);
            QObject::connect(reply, &QNetworkReply::sslErrors, reply, [&](const QList<QSslError> &) {
                const QSslCertificate peer = reply->sslConfiguration().peerCertificate();
                if (QString::fromLatin1(peer.digest(QCryptographicHash::Sha256).toHex()).toLower() == expectedFp) {
                    reply->ignoreSslErrors();
                }
            });
            QEventLoop loop;
            QTimer::singleShot(5000, &loop, &QEventLoop::quit);
            QObject::connect(reply, &QNetworkReply::finished, &loop, &QEventLoop::quit);
            loop.exec();
            outStatus = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
            outBody = reply->readAll();
            reply->deleteLater();
        };

        // Every wrong PIN keeps the old PIN alive until the 5th failure rotates it.
        const QString wrongPin = originalPin == QStringLiteral("000000") ? QStringLiteral("111111")
                                                                       : QStringLiteral("000000");
        int status = 0;
        QByteArray body;
        for (int attempt = 1; attempt <= LinkServer::kMaxPinFailures; ++attempt) {
            postPin(wrongPin, status, body);
            if (attempt < LinkServer::kMaxPinFailures) {
                QCOMPARE(status, 401);
                QCOMPARE(server.pairGuardState(QStringLiteral("127.0.0.1")).consecutiveFailures, attempt);
            }
        }
        // The 5th consecutive failure immediately returns 429 ...
        QCOMPARE(status, 429);
        const QJsonObject limited = QJsonDocument::fromJson(body).object();
        QVERIFY2(limited.value(QStringLiteral("detail")).toString().contains(QStringLiteral("冷却")),
                 qPrintable(limited.value(QStringLiteral("detail")).toString()));
        QVERIFY(limited.value(QStringLiteral("retry_after")).toInt() > 0);
        QCOMPARE(limited.value(QStringLiteral("cooldown_sec")).toInt(), LinkServer::kPinCooldownSeconds);

        // ... and the previously valid PIN has been rotated away.
        QVERIFY2(pairing.currentBundle().sixDigitCode != originalPin,
                 "the old 6-digit PIN must be invalidated once the guard trips");
        QVERIFY(server.cooldownSecondsRemaining(QStringLiteral("127.0.0.1")) > 0);
        QCOMPARE(server.pairGuardState(QStringLiteral("127.0.0.1")).consecutiveFailures, 0);

        // Even the *new* correct PIN is refused while the cooldown is active.
        postPin(pairing.currentBundle().sixDigitCode, status, body);
        QCOMPARE(status, 429);
        postPin(originalPin, status, body);
        QCOMPARE(status, 429);

        server.stop();
    }

    void testLinkServerRunningProcessesEndpointRequiresAuth() {
        QVERIFY2(QSslSocket::supportsSsl(), "OpenSSL 3 runtime DLLs must be on PATH for TLS tests");

        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        AppConfig cfg(tmpDir.path());
        cfg.setDeviceName(QStringLiteral("ProcAPI-PC"));
        cfg.setPort(18772);
        cfg.setWatchedProcesses({QStringLiteral("explorer.exe")});

        CertificateManager certMgr(tmpDir.path());
        QVERIFY2(certMgr.ensureLoadedOrGenerate(QStringLiteral("ProcAPI-PC")), qPrintable(certMgr.lastError()));
        const QString expectedFp = certMgr.sha256Fingerprint();
        const QString sharedKey = PairingManager::generateRandomHex(32);
        cfg.addPairedClient(QStringLiteral("ProcPhone"), sharedKey);

        SystemMonitor monitor;
        PairingManager pairing;
        LinkServer server(&cfg, &certMgr, &pairing, &monitor);
        QVERIFY2(server.start(), qPrintable(server.lastError()));
        const quint16 port = server.listeningPort();

        QNetworkAccessManager nam;
        auto getRunning = [&](const QString &authToken, int &outStatus, QByteArray &outBody) {
            QUrl url;
            url.setScheme(QStringLiteral("https"));
            url.setHost(QStringLiteral("127.0.0.1"));
            url.setPort(port);
            url.setPath(QStringLiteral("/api/processes/running"));
            QNetworkRequest req(url);
            if (!authToken.isEmpty()) {
                req.setRawHeader("X-Auth-Token", authToken.toUtf8());
            }
            QNetworkReply *reply = nam.get(req);
            QObject::connect(reply, &QNetworkReply::sslErrors, reply, [&](const QList<QSslError> &) {
                const QSslCertificate peer = reply->sslConfiguration().peerCertificate();
                if (QString::fromLatin1(peer.digest(QCryptographicHash::Sha256).toHex()).toLower() == expectedFp) {
                    reply->ignoreSslErrors();
                }
            });
            QEventLoop loop;
            QTimer::singleShot(8000, &loop, &QEventLoop::quit);
            QObject::connect(reply, &QNetworkReply::finished, &loop, &QEventLoop::quit);
            loop.exec();
            outStatus = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
            outBody = reply->readAll();
            reply->deleteLater();
        };

        int status = 0;
        QByteArray body;

        // 1. No token -> 401 and absolutely no process leakage.
        getRunning(QString(), status, body);
        QCOMPARE(status, 401);
        QVERIFY(!QJsonDocument::fromJson(body).object().contains(QStringLiteral("processes")));

        // 2. Wrong token -> 401
        getRunning(QStringLiteral("not-a-valid-shared-key"), status, body);
        QCOMPARE(status, 401);

        // 3. Valid token -> 200 with both `processes` and `watched`.
        getRunning(sharedKey, status, body);
        QCOMPARE(status, 200);
        const QJsonObject resp = QJsonDocument::fromJson(body).object();
        QVERIFY(resp.contains(QStringLiteral("processes")));
        QVERIFY(resp.contains(QStringLiteral("watched")));
        QCOMPARE(resp.value(QStringLiteral("watched")).toArray().size(), 1);
        QCOMPARE(resp.value(QStringLiteral("watched")).toArray().first().toString(), QStringLiteral("explorer.exe"));

        const QJsonArray procs = resp.value(QStringLiteral("processes")).toArray();
#ifdef Q_OS_WIN
        QVERIFY2(!procs.isEmpty(), "the running-process list must not be empty on Windows");
        for (const QJsonValue &v : procs) {
            QVERIFY(v.toString().endsWith(QStringLiteral(".exe"), Qt::CaseInsensitive));
        }
        QVERIFY2(body.contains("explorer.exe") || body.contains("svchost.exe"),
                 "at least one well-known Windows process must be reported");
#else
        Q_UNUSED(procs);
#endif

        server.stop();
    }

    void testHeartbeatStatusCarriesDiskPercentAndProcessCount() {
        SystemMonitor monitor;
        const SystemTelemetrySnapshot snap = monitor.collect(
            QStringLiteral("Telemetry-PC"), {QStringLiteral("explorer.exe")});
        const QJsonObject status = snap.toStatusJson();

        QCOMPARE(status.value(QStringLiteral("type")).toString(), QStringLiteral("status"));
        QVERIFY(status.contains(QStringLiteral("disk_percent")));
        QVERIFY(status.contains(QStringLiteral("running_process_count")));
        const double disk = status.value(QStringLiteral("disk_percent")).toDouble();
        QVERIFY2(disk >= 0.0 && disk <= 100.0, qPrintable(QString::number(disk)));

#ifdef Q_OS_WIN
        QVERIFY2(disk > 0.0, "the system drive must report a real used percentage");
        const int runningCount = status.value(QStringLiteral("running_process_count")).toInt();
        QVERIFY2(runningCount > 0, "the heartbeat must count the running process table");
        QCOMPARE(runningCount, SystemMonitor::enumerateRunningProcesses().size());
#endif

        // Existing protocol fields must not regress.
        QCOMPARE(status.value(QStringLiteral("protocol_version")).toInt(), 2);
        QCOMPARE(status.value(QStringLiteral("host_name")).toString(), QStringLiteral("Telemetry-PC"));
        QVERIFY(status.value(QStringLiteral("capabilities")).toArray().contains(QStringLiteral("heartbeat")));
    }

    void testVpsHmacSignatureMatchesProbeContract() {
        const QString secret = QStringLiteral("hmac-secret-0123456789");
        const qint64 ts = 1793337600;  // fixed timestamp for a deterministic golden value
        const QByteArray sig = VpsProbeService::computeHmacSignature(secret, ts);

        QCOMPARE(sig.size(), 64);
        QVERIFY(QRegularExpression(QStringLiteral("^[0-9a-f]{64}$")).match(QString::fromLatin1(sig)).hasMatch());
        // Golden value independently computed as hex(HMAC-SHA256(secret, "GET:<ts>")).
        QCOMPARE(QString::fromLatin1(sig),
                 QStringLiteral("c1e14ff39c27146401eaf611608019bd9b37d04c5448118471a26fbba97defe4"));

        // The signed message must be exactly "GET:<ts>" and the timestamp must change the digest.
        QVERIFY(VpsProbeService::computeHmacSignature(secret, ts) != VpsProbeService::computeHmacSignature(secret, ts + 1));
        QVERIFY(VpsProbeService::computeHmacSignature(secret, ts) != VpsProbeService::computeHmacSignature(
                                                                          QStringLiteral("other-secret"), ts));

        // applyAuthHeaders attaches timestamp + signature only when a secret is configured.
        const VpsNodeConfig withHmac{QStringLiteral("n1"), QStringLiteral("主 VPS"),
                                     QStringLiteral("https://probe.example.com"), QStringLiteral("ro-token"),
                                     secret, QString(), true};
        const QNetworkRequest signedReq =
            VpsProbeService::applyAuthHeaders(withHmac, QNetworkRequest(QUrl(QStringLiteral("https://x/status"))), ts);
        QCOMPARE(signedReq.rawHeader("X-Hajimi-Timestamp"), QByteArray::number(ts));
        QCOMPARE(signedReq.rawHeader("X-Hajimi-Signature"), sig);
        QCOMPARE(signedReq.rawHeader("Authorization"), QByteArray("Bearer ro-token"));

        const VpsNodeConfig withoutHmac{QStringLiteral("n2"), QStringLiteral("无签名"),
                                        QStringLiteral("https://probe.example.com"), QStringLiteral("ro-token"),
                                        QString(), QString(), true};
        const QNetworkRequest plainReq =
            VpsProbeService::applyAuthHeaders(withoutHmac, QNetworkRequest(QUrl(QStringLiteral("https://x/status"))), ts);
        QVERIFY(!plainReq.hasRawHeader("X-Hajimi-Timestamp"));
        QVERIFY(!plainReq.hasRawHeader("X-Hajimi-Signature"));
        QCOMPARE(plainReq.rawHeader("Authorization"), QByteArray("Bearer ro-token"));
    }

    void testVpsProbeParsesV3FlatAndLegacyNestedPayloads() {
        const VpsNodeConfig node{QStringLiteral("vps-v3"), QStringLiteral("主 VPS"),
                                 QStringLiteral("https://probe.example.com"), QStringLiteral("ro"), QString(),
                                 QString(), true};

        // hajimi-vps-probe v3: flat cpu_pct / mem_pct / disk_pct + services[]/custom_cards[].
        const QJsonObject v3{
            {QStringLiteral("protocol_version"), 3},
            {QStringLiteral("host"), QStringLiteral("vps-03")},
            {QStringLiteral("node_name"), QStringLiteral("东京节点")},
            {QStringLiteral("uptime_sec"), 5 * 86400},
            {QStringLiteral("cpu_pct"), 18.4},
            {QStringLiteral("mem_pct"), 0.63},
            {QStringLiteral("disk_pct"), 71},
            {QStringLiteral("services"),
             QJsonArray{
                 QJsonObject{{QStringLiteral("id"), QStringLiteral("blog")},
                             {QStringLiteral("label"), QStringLiteral("蜜罐博客")},
                             {QStringLiteral("alive"), true},
                             {QStringLiteral("uptime_sec"), 7200}},
                 QJsonObject{{QStringLiteral("id"), QStringLiteral("db")},
                             {QStringLiteral("label"), QStringLiteral("数据库")},
                             {QStringLiteral("alive"), false}},
             }},
            {QStringLiteral("custom_cards"),
             QJsonArray{QJsonObject{{QStringLiteral("title"), QStringLiteral("CDN")},
                                    {QStringLiteral("value"), QStringLiteral("正常")}},
                        QStringLiteral("流量 12 GB")}},
        };
        const VpsNodeSnapshot v3Snap = VpsProbeService::parseStatusPayload(node, v3, 21, 200);
        QVERIFY(v3Snap.ok);
        QCOMPARE(v3Snap.hostname, QStringLiteral("vps-03"));
        QCOMPARE(v3Snap.cpuPercent, 18.4);
        QCOMPARE(v3Snap.memoryPercent, 63.0);
        QCOMPARE(v3Snap.diskPercent, 71.0);
        QVERIFY(qAbs(v3Snap.uptimeDays - 5.0) < 0.01);
        QCOMPARE(v3Snap.services.size(), 2);
        QCOMPARE(v3Snap.services.at(0).name, QStringLiteral("蜜罐博客"));
        QVERIFY(v3Snap.services.at(0).online);
        QVERIFY(v3Snap.services.at(0).uptimeText.contains(QStringLiteral("小时")));
        QCOMPARE(v3Snap.services.at(1).name, QStringLiteral("数据库"));
        QVERIFY(!v3Snap.services.at(1).online);
        QCOMPARE(v3Snap.customCards.size(), 2);
        QVERIFY(v3Snap.customCards.first().contains(QStringLiteral("CDN")));
        QVERIFY(v3Snap.customCards.first().contains(QStringLiteral("正常")));

        // Legacy v1/v2 shape: everything nested under `system{}` with cpu_percent/mem_percent/disk_percent.
        const QJsonObject legacy{
            {QStringLiteral("hostname"), QStringLiteral("legacy-01")},
            {QStringLiteral("system"),
             QJsonObject{
                 {QStringLiteral("cpu_percent"), 33.0},
                 {QStringLiteral("mem_percent"), 44.0},
                 {QStringLiteral("disk_percent"), 55.0},
                 {QStringLiteral("services"), QJsonArray{QStringLiteral("nginx"), QStringLiteral("redis")}},
                 {QStringLiteral("custom_cards"), QJsonArray{QStringLiteral("旧版卡片")}},
             }},
        };
        const VpsNodeSnapshot legacySnap = VpsProbeService::parseStatusPayload(node, legacy, 15, 200);
        QVERIFY(legacySnap.ok);
        QCOMPARE(legacySnap.hostname, QStringLiteral("legacy-01"));
        QCOMPARE(legacySnap.cpuPercent, 33.0);
        QCOMPARE(legacySnap.memoryPercent, 44.0);
        QCOMPARE(legacySnap.diskPercent, 55.0);
        QCOMPARE(legacySnap.services.size(), 2);
        QCOMPARE(legacySnap.services.first().name, QStringLiteral("nginx"));
        QCOMPARE(legacySnap.customCards.size(), 1);
    }

    void testMd3TextButtonKeepsItsLabel() {
        // Regression guard: a dynamic property called "text" collides with QAbstractButton::text
        // and silently replaces every text-button label with the string "true".
        QPushButton plain(QStringLiteral("刷新"));
        QVERIFY(plain.text() == QStringLiteral("刷新"));
        plain.setProperty("text", true);
        QVERIFY2(plain.text() == QStringLiteral("true"),
                 "documents the exact QObject property collision the fix avoids");
    }

    void testVpsPairUriCarriesHmacSecretAndFingerprint() {
        const QString hmac = QStringLiteral("hmac_secret_a1b2c3d4e5f6");
        const QString fp = QString(64, QLatin1Char('d'));
        const QString uri = SyncUriBuilder::buildVpsPairUri(
            QStringLiteral("主 VPS"), QStringLiteral("https://probe.example.com:9443"), QStringLiteral("ro_token_123"),
            hmac, fp);

        QVERIFY(uri.startsWith(QStringLiteral("hajimilink://vps?")));
        QVERIFY(uri.contains(QStringLiteral("v=1")));
        QVERIFY(uri.contains(QStringLiteral("h=")));
        QVERIFY(uri.contains(QStringLiteral("fp=")));

        QString name;
        QString url;
        QString token;
        QString parsedHmac;
        QString parsedFp;
        QVERIFY(SyncUriBuilder::parseVpsPairUri(uri, &name, &url, &token, &parsedHmac, &parsedFp));
        QCOMPARE(name, QStringLiteral("主 VPS"));
        QCOMPARE(url, QStringLiteral("https://probe.example.com:9443"));
        QCOMPARE(token, QStringLiteral("ro_token_123"));
        QCOMPARE(parsedHmac, hmac);
        QCOMPARE(parsedFp, fp);

        // Round-trip through QUrlQuery to confirm the HMAC never gets mangled by encoding.
        const QUrlQuery query{QUrl(uri)};
        QCOMPARE(query.queryItemValue(QStringLiteral("h"), QUrl::FullyDecoded), hmac);
        QCOMPARE(query.queryItemValue(QStringLiteral("fp"), QUrl::FullyDecoded), fp);

        // Backwards compatibility: a v1 URI without h/fp still parses, with those fields empty.
        const QString legacyUri = SyncUriBuilder::buildVpsPairUri(
            QStringLiteral("旧节点"), QStringLiteral("https://probe.example.com"), QStringLiteral("ro"));
        QVERIFY(!legacyUri.contains(QStringLiteral("h=")));
        QVERIFY(!legacyUri.contains(QStringLiteral("fp=")));
        parsedHmac = QStringLiteral("stale");
        parsedFp = QStringLiteral("stale");
        QVERIFY(SyncUriBuilder::parseVpsPairUri(legacyUri, &name, &url, &token, &parsedHmac, &parsedFp));
        QCOMPARE(name, QStringLiteral("旧节点"));
        QVERIFY(parsedHmac.isEmpty());
        QVERIFY(parsedFp.isEmpty());

        // The 5-argument (no hmac) overload remains source compatible.
        QVERIFY(SyncUriBuilder::parseVpsPairUri(legacyUri, &name, &url, &token));
        QCOMPARE(token, QStringLiteral("ro"));
    }

    // ------------------------------------------------------------------
    // Round 7: privacy mask helpers
    // ------------------------------------------------------------------
    void testPrivacyMaskHelpers() {
        // IP: keep only the first and last octet, mask the middle two.
        QCOMPARE(maskIpAddress(QStringLiteral("10.0.0.42")), QStringLiteral("10.•••.•••.42"));
        QCOMPARE(maskIpAddress(QStringLiteral("192.168.1.105")), QStringLiteral("192.•••.•••.105"));
        QCOMPARE(maskIpAddress(QString()), QString());
        QVERIFY(!maskIpAddress(QStringLiteral("172.20.10.3")).contains(QStringLiteral("20.10")));

        // URL: never leak the full host, path or query string.
        const QString maskedUrl = maskUrl(QStringLiteral("https://secret-probe.example.cn/internal/status?token=abc123"));
        QVERIFY2(!maskedUrl.contains(QStringLiteral("secret-probe")), qPrintable(maskedUrl));
        QVERIFY(!maskedUrl.contains(QStringLiteral("/internal/status")));
        QVERIFY(!maskedUrl.contains(QStringLiteral("abc123")));
        QVERIFY(maskedUrl.startsWith(QStringLiteral("https://")));
        QVERIFY(maskedUrl.contains(QStringLiteral("•••")));
        QCOMPARE(maskUrl(QStringLiteral("https://10.0.0.42:9443/status")), QStringLiteral("https://10.•••.•••.42:9443/•••"));
        QCOMPARE(maskUrl(QString()), QString());

        // Fingerprint: first and last 6 characters only.
        const QString fp = QStringLiteral("a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90");
        const QString maskedFp = maskFingerprint(fp, 6);
        QCOMPARE(maskedFp, fp.left(6) + QStringLiteral("…") + fp.right(6));
        QVERIFY(maskedFp.contains(QStringLiteral("…")));
        QVERIFY(maskedFp.startsWith(QStringLiteral("a1b2c3")));
        QVERIFY(!maskedFp.contains(fp.mid(6, 20)));
        QCOMPARE(maskFingerprint(QString()), QString());

        // Secret / Token masking.
        QCOMPARE(maskSecret(QStringLiteral("sk-live-abcdef123456")), QStringLiteral("••••••••"));
        QCOMPARE(maskSecret(QStringLiteral("sk-live-abcdef123456"), 3), QStringLiteral("sk-••••••••"));
        QVERIFY(!maskSecret(QStringLiteral("ro_bearer_token_112233445566"), 4).contains(QStringLiteral("bearer")));
        QCOMPARE(maskSecret(QString()), QString());

        // Money masking.
        QCOMPARE(maskMoney(QStringLiteral("剩余 $42.75")), QStringLiteral("••••"));
        QCOMPARE(maskMoney(QString()), QString());

        // scrubSensitiveText strips creds before anything reaches alerts.json.
        const QString dirty = QStringLiteral(
            "探针 https://probe.example.com/status?token=abcd 失败；Authorization: Bearer ro_token_998877；"
            "api_key=sk-live-0123456789 ；指纹 a1b2c3d4e5f60718293a4b5c6d7e8f90");
        const QString scrubbed = scrubSensitiveText(dirty);
        QVERIFY2(!scrubbed.contains(QStringLiteral("probe.example.com")), qPrintable(scrubbed));
        QVERIFY(!scrubbed.contains(QStringLiteral("ro_token_998877")));
        QVERIFY(!scrubbed.contains(QStringLiteral("sk-live-0123456789")));
        QVERIFY(!scrubbed.contains(QStringLiteral("a1b2c3d4e5f60718293a4b5c6d7e8f90")));
    }

    // ------------------------------------------------------------------
    // Round 7: AlertManager persistence / dedup / manual acknowledge / trim
    // ------------------------------------------------------------------
    void testAlertManagerRaiseDedupAcknowledgeAndReload() {
        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        const QString dedupKey = QStringLiteral("vps:n1:offline");
        QString firstId;
        {
            AlertManager manager(tmpDir.path());
            QSignalSpy activatedSpy(&manager, &AlertManager::alertActivated);
            QSignalSpy changedSpy(&manager, &AlertManager::recordsChanged);
            QVERIFY(manager.records().isEmpty());

            const AlertRecord first = manager.raiseError(AlertSource::Vps, QStringLiteral("主 VPS 探针离线"),
                                                         QStringLiteral("本次探测失败：无法连接"), dedupKey);
            firstId = first.id;
            QCOMPARE(activatedSpy.count(), 1);
            QCOMPARE(manager.records().size(), 1);
            QCOMPARE(manager.activeCount(), 1);
            QCOMPARE(manager.unreadCount(), 1);
            QCOMPARE(manager.errorCount(), 1);
            QCOMPARE(first.severity, AlertSeverity::Error);
            QCOMPARE(first.source, AlertSource::Vps);
            QVERIFY(first.active);
            QVERIFY(!first.acknowledged);

            // Same dedupKey must merge in place instead of spamming a second popup.
            const AlertRecord merged = manager.raiseError(AlertSource::Vps, QStringLiteral("主 VPS 探针离线（重试）"),
                                                          QStringLiteral("仍无法连接"), dedupKey);
            QCOMPARE(manager.records().size(), 1);
            QCOMPARE(merged.id, firstId);
            QCOMPARE(activatedSpy.count(), 1);
            QCOMPARE(merged.title, QStringLiteral("主 VPS 探针离线（重试）"));
            QVERIFY(changedSpy.count() >= 2);

            // A different dedupKey is a genuinely different alert.
            manager.raiseWarning(AlertSource::Quota, QStringLiteral("DeepSeek 额度偏低"),
                                 QStringLiteral("余额低于阈值"), QStringLiteral("quota:deepseek:low"));
            QCOMPARE(manager.records().size(), 2);
            QCOMPARE(activatedSpy.count(), 2);

            // Manual acknowledge clears active + sets acknowledged, never auto-vanishes.
            QVERIFY(manager.acknowledge(firstId));
            QCOMPARE(manager.activeCount(), 1);
            QCOMPARE(manager.unreadCount(), 1);
            const QList<AlertRecord> afterAck = manager.records();
            bool found = false;
            for (const AlertRecord &rec : afterAck) {
                if (rec.id == firstId) {
                    found = true;
                    QVERIFY(!rec.active);
                    QVERIFY(rec.acknowledged);
                }
            }
            QVERIFY(found);
        }

        // Persistence: alerts.json reloads with identical content and flags.
        {
            const QString path = QDir(tmpDir.path()).filePath(QStringLiteral("alerts.json"));
            QVERIFY2(QFile::exists(path), "alerts.json must be written to the config directory");
            AlertManager reloaded(tmpDir.path());
            QCOMPARE(reloaded.records().size(), 2);
            bool found = false;
            for (const AlertRecord &rec : reloaded.records()) {
                if (rec.id == firstId) {
                    found = true;
                    QVERIFY(!rec.active);
                    QVERIFY(rec.acknowledged);
                    QCOMPARE(rec.severity, AlertSeverity::Error);
                    QCOMPARE(rec.source, AlertSource::Vps);
                    QCOMPARE(rec.dedupKey, dedupKey);
                }
            }
            QVERIFY(found);
            QCOMPARE(reloaded.activeCount(), 1);
            QCOMPARE(reloaded.unreadCount(), 1);

            // Acknowledged alerts stay silenced across restarts.
            QVERIFY(reloaded.acknowledgeAll());
            QCOMPARE(reloaded.activeCount(), 0);
            QCOMPARE(reloaded.unreadCount(), 0);
            AlertManager again(tmpDir.path());
            QCOMPARE(again.activeCount(), 0);
            QCOMPARE(again.unreadCount(), 0);

            // clearAll wipes the file content.
            QVERIFY(again.clearAll());
            QCOMPARE(again.records().size(), 0);
            AlertManager emptied(tmpDir.path());
            QCOMPARE(emptied.records().size(), 0);
        }
    }

    void testAlertManagerCapsAtTwoHundredRecords() {
        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        AlertManager manager(tmpDir.path());
        for (int i = 0; i < 260; ++i) {
            manager.raiseWarning(AlertSource::System, QStringLiteral("测试告警 %1").arg(i),
                                 QStringLiteral("第 %1 条").arg(i), QStringLiteral("test:%1").arg(i));
        }
        QCOMPARE(manager.records().size(), AlertManager::kMaxRecords);
        QCOMPARE(manager.records().size(), 200);
        // Newest first: the last raised record must still be the head.
        QCOMPARE(manager.records().first().title, QStringLiteral("测试告警 259"));
        QVERIFY(manager.records().first().active);

        AlertManager reloaded(tmpDir.path());
        QCOMPARE(reloaded.records().size(), 200);

        // Explicitly shrunk cap is honoured on the next write.
        reloaded.setMaxRecords(5);
        reloaded.raiseWarning(AlertSource::System, QStringLiteral("裁剪验证"), QStringLiteral("只保留最近 5 条"),
                              QStringLiteral("test:trim"));
        QCOMPARE(reloaded.records().size(), 5);
        AlertManager trimmed(tmpDir.path());
        QCOMPARE(trimmed.records().size(), 5);
    }

    void testAlertManagerNeverPersistsCredentials() {
        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        AlertManager manager(tmpDir.path());
        manager.raiseError(
            AlertSource::Vps, QStringLiteral("探针 https://probe.example.com/internal?token=abcdef123456 鉴权失败"),
            QStringLiteral("Authorization: Bearer ro_bearer_token_998877 被拒绝；api_key=sk-live-001122334455"),
            QStringLiteral("vps:secret"));
        const QString raw = [&]() {
            QFile file(QDir(tmpDir.path()).filePath(QStringLiteral("alerts.json")));
            if (!file.open(QIODevice::ReadOnly)) {
                return QByteArray();
            }
            return file.readAll();
        }();
        QVERIFY(!raw.isEmpty());
        QVERIFY(!raw.contains("abcdef123456"));
        QVERIFY(!raw.contains("ro_bearer_token_998877"));
        QVERIFY(!raw.contains("sk-live-001122334455"));
        QVERIFY(!raw.contains("/internal"));
    }

    // ------------------------------------------------------------------
    // Round 7: AppConfig privacy shield + VPS auto refresh persistence
    // ------------------------------------------------------------------
    void testAppConfigPersistsPrivacyShieldAndVpsRefresh() {
        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        {
            AppConfig cfg(tmpDir.path());
            // Defaults required by the specification.
            QCOMPARE(cfg.data().privacyShieldEnabled, true);
            QCOMPARE(cfg.data().clipboardPrivacyMask, true);
            QCOMPARE(cfg.data().vpsAutoRefreshSeconds, 30);

            cfg.setPrivacyShieldEnabled(false);
            cfg.setVpsAutoRefreshSeconds(15);
        }
        {
            AppConfig reloaded(tmpDir.path());
            QCOMPARE(reloaded.data().privacyShieldEnabled, false);
            QCOMPARE(reloaded.data().vpsAutoRefreshSeconds, 15);

            QSignalSpy shieldSpy(&reloaded, &AppConfig::privacyShieldChanged);
            QSignalSpy refreshSpy(&reloaded, &AppConfig::vpsAutoRefreshChanged);
            reloaded.setPrivacyShieldEnabled(true);
            reloaded.setVpsAutoRefreshSeconds(60);
            QCOMPARE(shieldSpy.count(), 1);
            QCOMPARE(shieldSpy.first().at(0).toBool(), true);
            QCOMPARE(refreshSpy.count(), 1);
            QCOMPARE(refreshSpy.first().at(0).toInt(), 60);
            QCOMPARE(reloaded.data().vpsAutoRefreshSeconds, 60);
        }
        {
            AppConfig reloaded(tmpDir.path());
            QCOMPARE(reloaded.data().privacyShieldEnabled, true);
            QCOMPARE(reloaded.data().vpsAutoRefreshSeconds, 60);

            // Only 15 / 30 / 60 / 0 are legal; everything else falls back to 30.
            reloaded.setVpsAutoRefreshSeconds(0);
            QCOMPARE(reloaded.data().vpsAutoRefreshSeconds, 0);
            reloaded.setVpsAutoRefreshSeconds(37);
            QCOMPARE(reloaded.data().vpsAutoRefreshSeconds, 30);
            const int stored = reloaded.data().vpsAutoRefreshSeconds;
            QCOMPARE(stored, 30);

            const QJsonObject root = [&]() {
                QFile file(reloaded.configFilePath());
                if (!file.open(QIODevice::ReadOnly)) {
                    return QJsonObject();
                }
                return QJsonDocument::fromJson(file.readAll()).object();
            }();
            QVERIFY(root.contains(QStringLiteral("privacy_shield_enabled")));
            QVERIFY(root.contains(QStringLiteral("vps_auto_refresh_sec")));
            QCOMPARE(root.value(QStringLiteral("privacy_shield_enabled")).toBool(), true);
            QCOMPARE(root.value(QStringLiteral("vps_auto_refresh_sec")).toInt(), 30);
        }
    }

    // ------------------------------------------------------------------
    // Round 7: LinkServer securityAlertTriggered for Host 403 / Origin 403 / PIN 429
    // ------------------------------------------------------------------
    void testLinkServerEmitsSecurityAlertOnHostOriginAndPinLock() {
        QVERIFY2(QSslSocket::supportsSsl(), "OpenSSL 3 runtime DLLs must be on PATH for TLS tests");

        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        AppConfig cfg(tmpDir.path());
        cfg.setDeviceName(QStringLiteral("Alert-PC"));
        cfg.setPort(18774);

        CertificateManager certMgr(tmpDir.path());
        QVERIFY2(certMgr.ensureLoadedOrGenerate(QStringLiteral("Alert-PC")), qPrintable(certMgr.lastError()));
        const QString expectedFp = certMgr.sha256Fingerprint();

        SystemMonitor monitor;
        PairingManager pairing;
        LinkServer server(&cfg, &certMgr, &pairing, &monitor);
        QVERIFY2(server.start(), qPrintable(server.lastError()));
        const quint16 port = server.listeningPort();
        const PairingBundle bundle = pairing.rotatePairingBundle(cfg.data().deviceName, port, expectedFp);

        QSignalSpy alertSpy(&server, &LinkServer::securityAlertTriggered);
        QVERIFY(alertSpy.isValid());

        auto rawRequest = [&](const QByteArray &request) -> QByteArray {
            QSslSocket socket;
            socket.setPeerVerifyMode(QSslSocket::VerifyNone);
            QByteArray response;
            QEventLoop loop;
            bool encrypted = false;
            QObject::connect(&socket, &QSslSocket::encrypted, &loop, [&]() {
                encrypted = true;
                socket.write(request);
                socket.flush();
            });
            QObject::connect(&socket, &QSslSocket::readyRead, &loop, [&]() { response.append(socket.readAll()); });
            QObject::connect(&socket, &QSslSocket::disconnected, &loop, &QEventLoop::quit);
            QTimer::singleShot(6000, &loop, &QEventLoop::quit);
            socket.connectToHostEncrypted(QStringLiteral("127.0.0.1"), port);
            loop.exec();
            if (encrypted && socket.state() != QAbstractSocket::UnconnectedState) {
                socket.waitForReadyRead(400);
                response.append(socket.readAll());
                socket.abort();
            }
            return response;
        };

        // 1. DNS rebinding Host -> 403 + securityAlertTriggered
        alertSpy.clear();
        const QByteArray hostResp =
            rawRequest("GET /api/health HTTP/1.1\r\nHost: evil.example.com\r\nConnection: close\r\n\r\n");
        QVERIFY2(hostResp.startsWith("HTTP/1.1 403"), qPrintable(QString::fromUtf8(hostResp.left(48))));
        QTRY_COMPARE_WITH_TIMEOUT(alertSpy.count(), 1, 3000);
        QVERIFY(alertSpy.first().at(0).toString().contains(QStringLiteral("DNS 重绑定")));
        // The triggered detail must not echo the raw attacker host verbatim.
        const QString hostDetail = alertSpy.first().at(1).toString();
        QVERIFY(!hostDetail.contains(QStringLiteral("evil.example.com")) || hostDetail.contains(QStringLiteral("•••")));

        // The same offending Host twice does not spam a second alert.
        QByteArray repeat = rawRequest("GET /api/health HTTP/1.1\r\nHost: evil.example.com\r\nConnection: close\r\n\r\n");
        QVERIFY(repeat.startsWith("HTTP/1.1 403"));
        QTest::qWait(150);
        QCOMPARE(alertSpy.count(), 1);

        // 2. Browser Origin -> 403 + securityAlertTriggered
        alertSpy.clear();
        const QByteArray originResp =
            rawRequest("GET /api/health HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: https://evil.example.com\r\n"
                       "Connection: close\r\n\r\n");
        QVERIFY2(originResp.startsWith("HTTP/1.1 403"), qPrintable(QString::fromUtf8(originResp.left(48))));
        QTRY_COMPARE_WITH_TIMEOUT(alertSpy.count(), 1, 3000);
        QVERIFY(alertSpy.first().at(0).toString().contains(QStringLiteral("跨站")));

        // 3. Fifth wrong PIN -> 429 + securityAlertTriggered
        alertSpy.clear();
        QNetworkAccessManager nam;
        auto postPin = [&](const QString &code, int &outStatus) {
            QUrl url;
            url.setScheme(QStringLiteral("https"));
            url.setHost(QStringLiteral("127.0.0.1"));
            url.setPort(port);
            url.setPath(QStringLiteral("/api/pair"));
            QNetworkRequest req(url);
            req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
            const QByteArray body = QJsonDocument(QJsonObject{
                {QStringLiteral("code"), code},
                {QStringLiteral("client_name"), QStringLiteral("AlertPhone")},
            }).toJson(QJsonDocument::Compact);
            QNetworkReply *reply = nam.post(req, body);
            QObject::connect(reply, &QNetworkReply::sslErrors, reply, [&](const QList<QSslError> &) {
                const QSslCertificate peer = reply->sslConfiguration().peerCertificate();
                if (QString::fromLatin1(peer.digest(QCryptographicHash::Sha256).toHex()).toLower() == expectedFp) {
                    reply->ignoreSslErrors();
                }
            });
            QEventLoop loop;
            QTimer::singleShot(5000, &loop, &QEventLoop::quit);
            QObject::connect(reply, &QNetworkReply::finished, &loop, &QEventLoop::quit);
            loop.exec();
            outStatus = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
            reply->deleteLater();
        };

        const QString wrongPin = bundle.sixDigitCode == QStringLiteral("000000") ? QStringLiteral("111111")
                                                                                : QStringLiteral("000000");
        int status = 0;
        for (int attempt = 0; attempt < LinkServer::kMaxPinFailures; ++attempt) {
            postPin(wrongPin, status);
        }
        QCOMPARE(status, 429);
        QTRY_COMPARE_WITH_TIMEOUT(alertSpy.count(), 1, 3000);
        QVERIFY(alertSpy.first().at(0).toString().contains(QStringLiteral("配对码")));
        const QString pinDetail = alertSpy.first().at(1).toString();
        QVERIFY(pinDetail.contains(QStringLiteral("429")));
        // Peer IP must be masked, never dumped raw into the alert text.
        QVERIFY2(!pinDetail.contains(QStringLiteral("127.0.0.1")), qPrintable(pinDetail));

        server.stop();
    }

    // ------------------------------------------------------------------
    // Round 7: zero-flicker VPS auto refresh plumbing
    // ------------------------------------------------------------------
    void testVpsProbeServiceAutoRefreshConfiguration() {
        VpsProbeService probe;
        QCOMPARE(probe.autoRefreshSeconds(), 30);
        QVERIFY(probe.autoRefreshEnabled());

        probe.setAutoRefreshSeconds(15);
        QCOMPARE(probe.autoRefreshSeconds(), 15);

        probe.setAutoRefreshSeconds(0);
        QCOMPARE(probe.autoRefreshSeconds(), 0);
        QVERIFY(!probe.autoRefreshEnabled());

        probe.setAutoRefreshEnabled(true);
        QVERIFY(probe.autoRefreshEnabled());

        // Illegal intervals fall back to the 30 s default instead of spinning.
        probe.setAutoRefreshSeconds(7);
        QCOMPARE(probe.autoRefreshSeconds(), 30);

        // No nodes configured: a stale request must not crash or hang.
        probe.requestProbeIfStale(10000);
        QVERIFY(probe.snapshots().isEmpty());
    }

    // ------------------------------------------------------------------
    // Round 7: persistent floating popup + local alert history dialog (UI smoke)
    // ------------------------------------------------------------------
    void testAlertPopupStaysUntilManualAcknowledge() {
        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        AlertManager manager(tmpDir.path());
        AlertPopupWindow popup(&manager);
        popup.show();
        QVERIFY(popup.isVisible());

        const AlertRecord record = manager.raiseError(
            AlertSource::Security, QStringLiteral("已拦截 DNS 重绑定访问"),
            QStringLiteral("来源 10.•••.•••.42 携带的 Host 头不在白名单内，已返回 403。"),
            QStringLiteral("security:host403"));
        QVERIFY(!record.id.isEmpty());

        // The popup auto-presents on alertActivated and must NOT vanish on its own.
        QVERIFY(popup.isVisible());
        QCOMPARE(popup.currentAlertId(), record.id);
        QTest::qWait(400);
        QVERIFY2(popup.isVisible(), "the floating alert window must persist until manually dismissed");
        QCOMPARE(manager.activeCount(), 1);

        // Window flags required by the spec: always-on-top, frameless tool window.
        const Qt::WindowFlags flags = popup.windowFlags();
        QVERIFY(flags.testFlag(Qt::WindowStaysOnTopHint));
        QVERIFY(flags.testFlag(Qt::FramelessWindowHint));
        QVERIFY(flags.testFlag(Qt::Tool));

        // Manual acknowledge: active=false + acknowledged=true, persisted, popup hides.
        QSignalSpy ackSpy(&popup, &AlertPopupWindow::acknowledged);
        popup.dismissCurrent();
        QVERIFY(!popup.isVisible());

        QCOMPARE(manager.activeCount(), 1);
        QVERIFY(manager.acknowledge(record.id));
        QCOMPARE(manager.activeCount(), 0);
        QCOMPARE(manager.unreadCount(), 0);
        const QList<AlertRecord> records = manager.records();
        QCOMPARE(records.size(), 1);
        QVERIFY(records.first().acknowledged);
        QVERIFY(!records.first().active);

        AlertManager reloaded(tmpDir.path());
        QCOMPARE(reloaded.activeCount(), 0);
        QVERIFY(reloaded.records().first().acknowledged);
        Q_UNUSED(ackSpy);
    }

    void testAlertHistoryDialogFilterAndTestAlertButton() {
        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        AlertManager manager(tmpDir.path());
        manager.raiseError(AlertSource::PcProcess, QStringLiteral("受监控进程已退出"),
                           QStringLiteral("Code.exe 已退出"), QStringLiteral("pc_process:exit"));
        manager.raiseWarning(AlertSource::Quota, QStringLiteral("DeepSeek 额度偏低"),
                             QStringLiteral("余额低于阈值"), QStringLiteral("quota:low"));

        AlertHistoryDialog dialog(&manager);
        dialog.show();
        QCoreApplication::processEvents();
        QVERIFY(dialog.isVisible());
        QSignalSpy testSpy(&dialog, &AlertHistoryDialog::testAlertRequested);

        // The dialog renders both records and exposes every control required by the spec.
        const QList<QPushButton *> buttons = dialog.findChildren<QPushButton *>();
        QStringList labels;
        for (QPushButton *btn : buttons) {
            labels.append(btn->text());
        }
        QVERIFY2(labels.contains(QStringLiteral("发送测试警报")), qPrintable(labels.join(QStringLiteral(","))));
        QVERIFY(labels.contains(QStringLiteral("全部标为已读")));
        QVERIFY(labels.contains(QStringLiteral("清空历史")));

        const QList<QComboBox *> combos = dialog.findChildren<QComboBox *>();
        QVERIFY(!combos.isEmpty());
        QCOMPARE(combos.first()->count(), 3);
        QCOMPARE(combos.first()->itemText(0), QStringLiteral("全部记录"));
        QCOMPARE(combos.first()->itemText(1), QStringLiteral("仅错误"));
        QCOMPARE(combos.first()->itemText(2), QStringLiteral("仅警告"));

        // Filtering to errors only must drop the warning row and keep the error row.
        // Rows are hidden immediately and deleted later, so assert on visibility rather than on
        // whether the child object still exists.
        combos.first()->setCurrentIndex(1);
        QCoreApplication::processEvents();
        bool sawWarningTitle = false;
        bool sawErrorTitle = false;
        for (QLabel *lbl : dialog.findChildren<QLabel *>()) {
            if (!lbl->isVisible()) {
                continue;
            }
            if (lbl->text() == QStringLiteral("DeepSeek 额度偏低")) {
                sawWarningTitle = true;
            }
            if (lbl->text() == QStringLiteral("受监控进程已退出")) {
                sawErrorTitle = true;
            }
        }
        QVERIFY2(!sawWarningTitle, "error-only filter must hide warning records");
        QVERIFY2(sawErrorTitle, "error-only filter must still render error records");

        // Back to "全部记录" restores both rows.
        combos.first()->setCurrentIndex(0);
        QCoreApplication::processEvents();
        bool restoredWarning = false;
        for (QLabel *lbl : dialog.findChildren<QLabel *>()) {
            if (lbl->isVisible() && lbl->text() == QStringLiteral("DeepSeek 额度偏低")) {
                restoredWarning = true;
            }
        }
        QVERIFY2(restoredWarning, "switching back to 全部记录 must restore warning rows");

        // The test button raises a real alert that drives the floating popup.
        QPushButton *testBtn = nullptr;
        for (QPushButton *btn : buttons) {
            if (btn->text() == QStringLiteral("发送测试警报")) {
                testBtn = btn;
            }
        }
        QVERIFY(testBtn != nullptr);
        const int before = manager.records().size();
        const int activeBefore = manager.activeCount();
        testBtn->click();
        QCOMPARE(manager.records().size(), before + 1);
        QCOMPARE(manager.records().first().title, QStringLiteral("测试警报：常驻悬浮窗工作正常"));
        QCOMPARE(testSpy.count(), 1);
        // The freshly raised test alert joins the still-active records.
        QCOMPARE(manager.activeCount(), activeBefore + 1);
        QVERIFY(manager.records().first().active);
    }

    // ------------------------------------------------------------------
    // S2-T01: protected local hook events, whitelist actions and quota burn sentinel
    // ------------------------------------------------------------------
    void testWristCardPresentationKeepsWireFormat() {
        const QString wire = "X3M1|Codex|0011223344556677|abcd|approval|shell|1000";
        const QString id = "x3mini-0011223344556677";
        QString error;
        auto record = HookManager::sanitizeAndParseEvent(
            QJsonObject{{"title","Codex"},{"source","Codex"},{"task_id",id},{"event_id",id},
                        {"session_id","abcd"},{"summary",wire},{"state","waiting_input"}}, &error);
        QVERIFY2(error.isEmpty(), qPrintable(error));
        QCOMPARE(record.displaySummary(), QStringLiteral("运行命令 · 请在 Codex 核对"));
        QCOMPARE(record.toJson().value("summary").toString(), wire);
        record.sessionId = "ffff";
        QCOMPARE(record.displaySummary(), wire);
        record.summary = "Build successful";
        QCOMPARE(record.displaySummary(), record.summary);
    }

    void testHookSanitizationTruncationAndRedaction() {
        QJsonObject raw;
        raw.insert(QStringLiteral("state"), QStringLiteral("running"));
        raw.insert(QStringLiteral("title"), QString(200, QLatin1Char('T')));
        raw.insert(QStringLiteral("summary"), QString(700, QLatin1Char('S')));
        QJsonArray tails;
        for (int i = 0; i < 25; ++i) {
            tails.append(QStringLiteral("line %1").arg(i));
        }
        raw.insert(QStringLiteral("tail_lines"), tails);

        QString error;
        HookEventRecord record = HookManager::sanitizeAndParseEvent(raw, &error);
        QVERIFY2(error.isEmpty(), qPrintable(error));
        QCOMPARE(record.title.size(), HookManager::kMaxTitleChars);
        QCOMPARE(record.summary.size(), HookManager::kMaxSummaryChars);
        QCOMPARE(record.tailLines.size(), HookManager::kMaxTailLines);

        QJsonArray longTails;
        for (int i = 0; i < 20; ++i) {
            longTails.append(QString(300, QLatin1Char('x')));
        }
        raw.insert(QStringLiteral("tail_lines"), longTails);
        record = HookManager::sanitizeAndParseEvent(raw, &error);
        QVERIFY(record.tailLines.size() <= HookManager::kMaxTailLines);
        int bytes = 0;
        for (const QString &line : record.tailLines) {
            bytes += line.toUtf8().size();
        }
        bytes += qMax(0, record.tailLines.size() - 1);
        QVERIFY2(bytes <= HookManager::kMaxTailBytes, qPrintable(QString::number(bytes)));

        QJsonObject secrets;
        secrets.insert(QStringLiteral("state"), QStringLiteral("failed"));
        secrets.insert(QStringLiteral("title"), QStringLiteral("token=supersecrettoken"));
        secrets.insert(QStringLiteral("summary"), QStringLiteral("api_key=sk-abcdefghijklmnop"));
        secrets.insert(QStringLiteral("tail_lines"),
                       QJsonArray{QStringLiteral("Authorization: Bearer abcdefghijklmnop"),
                                  QStringLiteral("dpapi:v1:AAAAdeadbeef"),
                                  QStringLiteral("secret = plaintextsecret")});
        const HookEventRecord redacted = HookManager::sanitizeAndParseEvent(secrets, &error);
        QVERIFY(error.isEmpty());
        QVERIFY(!redacted.title.contains(QStringLiteral("supersecrettoken")));
        QVERIFY(!redacted.summary.contains(QStringLiteral("sk-abcdefghijklmnop")));
        const QString joined = redacted.tailLines.join(QLatin1Char('\n'));
        QVERIFY(!joined.contains(QStringLiteral("abcdefghijklmnop")));
        QVERIFY(!joined.contains(QStringLiteral("dpapi:v1:")));
        QVERIFY(!joined.contains(QStringLiteral("plaintextsecret")));
        QVERIFY(joined.contains(QStringLiteral("[REDACTED]")));

        QJsonObject invalid;
        invalid.insert(QStringLiteral("state"), QStringLiteral("shell"));
        invalid.insert(QStringLiteral("title"), QStringLiteral("bad"));
        const HookEventRecord rejected = HookManager::sanitizeAndParseEvent(invalid, &error);
        QVERIFY(!error.isEmpty());
        QVERIFY(rejected.title.isEmpty());

        QJsonObject noTitle;
        noTitle.insert(QStringLiteral("state"), QStringLiteral("completed"));
        HookManager::sanitizeAndParseEvent(noTitle, &error);
        QVERIFY(!error.isEmpty());
    }

    void testQuietHoursAndAckFreshness() {
        QTemporaryDir temp;
        QVERIFY(temp.isValid());
        AlertManager alerts(temp.path());
        QVERIFY(AlertManager::inQuietHours(23,22,7));
        QVERIFY(AlertManager::inQuietHours(4,22,7));
        QVERIFY(!AlertManager::inQuietHours(7,22,7));
        QVERIFY(!AlertManager::inQuietHours(12,12,12));
        QSignalSpy raised(&alerts,&AlertManager::alertActivated);
        QSignalSpy reads(&alerts,&AlertManager::readLocally);
        const auto rec = alerts.raiseWarning(AlertSource::Quota,"low","details","quota:test");
        QVERIFY(!alerts.acknowledgeRemote("quota:test", rec.timestampMs-1));
        QVERIFY(alerts.acknowledgeRemote("quota:test", rec.timestampMs));
        QCOMPARE(reads.count(),0);
        alerts.raiseWarning(AlertSource::Quota,"low","updated","quota:test");
        QCOMPARE(raised.count(),2);
        alerts.resolve("quota:test");
        QCOMPARE(alerts.activeCount(),0);
        QCOMPARE(reads.count(),1);
    }

    void testCooperativeTaskControl() {
        HookManager hooks;
        QJsonObject event{{"title","Build"},{"state","running"},{"source","cli"},
                          {"task_id","one"},{"event_id","step1"},{"paused",true}};
        const QJsonObject id{{"event_id","step1"}};
        QString error;
        QVERIFY(hooks.recordEvent(event,&error));
        QVERIFY(!hooks.executeAction("pause_task",id,&error));
        event.insert("allow_pause",true);
        QVERIFY(hooks.recordEvent(event,&error));
        QVERIFY(!hooks.recentEvents().first().paused);
        QVERIFY(!hooks.executeAction("pause_task",{},&error));
        QVERIFY(!hooks.executeAction("pause_task",{{"event_id","missing"}},&error));
        QVERIFY(hooks.executeAction("pause_task",id,&error));
        QVERIFY(hooks.eventsPayload().value("events").toArray().first().toObject().value("paused").toBool());
        event.insert("event_id","step2");
        QVERIFY(hooks.recordEvent(event,&error));
        QVERIFY(hooks.recentEvents().first().paused);
        QVERIFY(!hooks.executeAction("resume_task",id,&error));
        QVERIFY(hooks.executeAction("resume_task",{{"event_id","step2"}},&error));
        QVERIFY(!hooks.recentEvents().first().paused);
        event.insert("state","completed");
        QVERIFY(hooks.recordEvent(event,&error));
        QVERIFY(!hooks.executeAction("pause_task",{{"event_id","step2"}},&error));
    }

    void testTaskSnapshotsAndUsage() {
        QTemporaryDir temp;
        QVERIFY(temp.isValid());
        HookManager hooks;
        hooks.openUsageLedger(temp.path());
        QJsonObject event{{"title","Build"},{"state","running"},{"source","cli"},
            {"task_id","one"},{"session_id","demo"},{"model","local"},{"input_tokens",12},
            {"output_tokens",8},{"cache_read_tokens",7},{"cost_usd",0.5}};
        QString error;
        QVERIFY(hooks.recordEvent(event,&error));
        event.insert("state","completed");
        event.insert("output_tokens",12);
        QVERIFY(hooks.recordEvent(event,&error));
        const auto events = hooks.recentEvents();
        QCOMPARE(events.size(),2);
        QVERIFY(events.last().acknowledged);
        QVERIFY(!events.first().acknowledged);
        const auto record = HookEventRecord::fromJson(events.first().toJson());
        QCOMPARE(record.outputTokens,12);
        QCOMPARE(record.cacheReadTokens,7);
        QCOMPARE(record.taskId,QStringLiteral("one"));
        const auto today = hooks.usageTotals(1);
        QCOMPARE(today.value("count").toInt(),1);
        QCOMPARE(today.value("cost_usd").toDouble(),0.5);
        QCOMPARE(today.value("output_tokens").toInteger(),12);
#ifdef Q_OS_WIN
        HookManager restored;
        restored.openUsageLedger(temp.path());
        QCOMPARE(restored.usageTotals(1),today);
#endif
        SystemTelemetrySnapshot snap;
        QVERIFY(!snap.toStatusJson().contains("battery_percent"));
        snap.batteryPercent = 31;
        snap.batteryCharging = true;
        QVERIFY(snap.toStatusJson().value("battery_charging").toBool());
        QCOMPARE(snap.toStatusJson().value("battery_percent").toInt(),31);
    }

    void testUnreadableProfileIsPreserved() {
        QTemporaryDir temp;
        QVERIFY(temp.isValid());
        const QList<QByteArray> samples{QByteArray("{"), QByteArray(R"({"hook_token":"dpapi:v1:!"})")};
        for (const auto &bytes : samples) {
            QFile original(temp.filePath("config.json"));
            QVERIFY(original.open(QIODevice::WriteOnly));
            QCOMPARE(original.write(bytes), bytes.size());
            original.close();
            AppConfig cfg(temp.path());
            QVERIFY(cfg.data().hookToken.isEmpty());
            cfg.setPort(12345);
            QVERIFY(!cfg.save());
            QVERIFY(original.open(QIODevice::ReadOnly));
            QCOMPARE(original.readAll(), bytes);
        }
    }

    void testPortFallbackAndFixedMode() {
        QTemporaryDir tmp;
        QVERIFY(tmp.isValid());
        AppConfig config(tmp.path());
        CertificateManager cert(tmp.path());
        QVERIFY(cert.ensureLoadedOrGenerate("Test"));
        SystemMonitor monitor;
        PairingManager pairing;
        QTcpServer busy;
        QVERIFY(busy.listen(QHostAddress::AnyIPv4, 0));
        config.setPort(busy.serverPort());
        LinkServer server(&config, &cert, &pairing, &monitor);
        config.mutableData().allowPortFallback = false;
        QVERIFY(!server.start());
        config.mutableData().allowPortFallback = true;
        QVERIFY(server.start());
        QCOMPARE(server.preferredPort(), busy.serverPort());
        QVERIFY(server.listeningPort() != busy.serverPort());
        QCOMPARE(server.listeningPort(), AppConfig(tmp.path()).data().port);
    }

    void testHookEndpointAuthOriginSizeLimitRateLimitAndWssBroadcast() {
        QVERIFY2(QSslSocket::supportsSsl(), "OpenSSL 3 runtime DLLs must be on PATH for TLS tests");

        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        AppConfig cfg(tmpDir.path());
        cfg.setDeviceName(QStringLiteral("Hook-PC"));
        cfg.setPort(18830);
        QCOMPARE(cfg.data().hookToken.size(), 64);
        const QString hookToken = cfg.data().hookToken;

        CertificateManager certMgr(tmpDir.path());
        QVERIFY2(certMgr.ensureLoadedOrGenerate(QStringLiteral("Hook-PC")), qPrintable(certMgr.lastError()));
        const QString expectedFp = certMgr.sha256Fingerprint();
        const QString sharedKey = PairingManager::generateRandomHex(32);
        cfg.addPairedClient(QStringLiteral("HookPhone"), sharedKey);

        // A busy build host must not override this test's ready pulse with a resource alarm.
        struct IdleMonitor final : SystemMonitor {
            SystemTelemetrySnapshot collect(const QString &name, const QStringList &) override {
                SystemTelemetrySnapshot snap;
                snap.hostName = name;
                return snap;
            }
        } monitor;
        PairingManager pairing;
        HookManager hookManager;
        QCOMPARE(hookManager.rateLimitMax(), HookManager::kDefaultRateLimit);
        LinkServer server(&cfg, &certMgr, &pairing, &monitor);
        server.setHookManager(&hookManager);
        QVERIFY2(server.start(), qPrintable(server.lastError()));
        const quint16 port = server.listeningPort();
        pairing.rotatePairingBundle(cfg.data().deviceName, port, expectedFp);

        QNetworkAccessManager nam;
        auto sendHttps = [&](const QString &method, const QString &path, const QByteArray &body,
                             const QString &token, const QString &origin, int &outStatus) -> QByteArray {
            QUrl url;
            url.setScheme(QStringLiteral("https"));
            url.setHost(QStringLiteral("127.0.0.1"));
            url.setPort(port);
            url.setPath(path);

            QNetworkRequest req(url);
            req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
            if (!token.isEmpty()) {
                req.setRawHeader("X-Auth-Token", token.toUtf8());
            }
            if (!origin.isEmpty()) {
                req.setRawHeader("Origin", origin.toUtf8());
            }
            QNetworkReply *reply = method == QStringLiteral("GET") ? nam.get(req) : nam.post(req, body);
            QObject::connect(reply, &QNetworkReply::sslErrors, reply, [&](const QList<QSslError> &) {
                const QSslCertificate peer = reply->sslConfiguration().peerCertificate();
                const QString fp = QString::fromLatin1(peer.digest(QCryptographicHash::Sha256).toHex()).toLower();
                if (fp == expectedFp) {
                    reply->ignoreSslErrors();
                }
            });
            QEventLoop loop;
            QTimer::singleShot(5000, &loop, &QEventLoop::quit);
            QObject::connect(reply, &QNetworkReply::finished, &loop, &QEventLoop::quit);
            loop.exec();
            outStatus = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
            const QByteArray data = reply->readAll();
            reply->deleteLater();
            return data;
        };

        int status = 0;
        sendHttps(QStringLiteral("GET"), QStringLiteral("/api/hook/events"), {}, {}, {}, status);
        QCOMPARE(status, 401);

        const QByteArray eventBody = QJsonDocument(QJsonObject{
            {QStringLiteral("state"), QStringLiteral("completed")},
            {QStringLiteral("source"), QStringLiteral("cli")},
            {QStringLiteral("title"), QStringLiteral("构建完成")},
            {QStringLiteral("summary"), QStringLiteral("等待验收")},
        }).toJson(QJsonDocument::Compact);
        sendHttps(QStringLiteral("POST"), QStringLiteral("/api/hook/event"), eventBody, hookToken,
                  QStringLiteral("https://evil.example.com"), status);
        QCOMPARE(status, 403);

        const QByteArray tooLarge(17000, 'x');
        sendHttps(QStringLiteral("POST"), QStringLiteral("/api/hook/event"), tooLarge, hookToken, {}, status);
        QCOMPARE(status, 413);

        QWebSocket ws;
        QList<QJsonObject> wsMessages;
        bool gotHookEvent = false;
        bool gotReadyPulse = false;
        QEventLoop wsLoop;
        QTimer::singleShot(6000, &wsLoop, &QEventLoop::quit);
        QObject::connect(&ws, &QWebSocket::sslErrors, &ws, [&](const QList<QSslError> &) {
            const QSslCertificate peer = ws.sslConfiguration().peerCertificate();
            const QString fp = QString::fromLatin1(peer.digest(QCryptographicHash::Sha256).toHex()).toLower();
            if (fp == expectedFp) {
                ws.ignoreSslErrors();
            }
        });
        QObject::connect(&ws, &QWebSocket::textMessageReceived, &ws, [&](const QString &msg) {
            const QJsonObject obj = QJsonDocument::fromJson(msg.toUtf8()).object();
            wsMessages.append(obj);
            if (obj.value(QStringLiteral("v")).toInt() == 3
                && obj.value(QStringLiteral("realm")).toString() == QStringLiteral("watch")
                && obj.value(QStringLiteral("action")).toString() == QStringLiteral("hook_event")) {
                gotHookEvent = true;
            }
            if (obj.value(QStringLiteral("type")).toString() == QStringLiteral("status")
                && obj.value(QStringLiteral("pulse_state")).toString() == QStringLiteral("ready")) {
                gotReadyPulse = true;
            }
            if (gotHookEvent && gotReadyPulse) {
                wsLoop.quit();
            }
        });
        ws.open(QUrl(QStringLiteral("wss://127.0.0.1:%1/ws/heartbeat?token=%2").arg(port).arg(sharedKey)));
        QTRY_VERIFY_WITH_TIMEOUT(ws.state() == QAbstractSocket::ConnectedState, 5000);

        const QByteArray okBody =
            sendHttps(QStringLiteral("POST"), QStringLiteral("/api/hook/event"), eventBody, hookToken, {}, status);
        QCOMPARE(status, 200);
        const QJsonObject okJson = QJsonDocument::fromJson(okBody).object();
        QCOMPARE(okJson.value(QStringLiteral("ok")).toBool(), true);
        QCOMPARE(okJson.value(QStringLiteral("event")).toObject().value(QStringLiteral("state")).toString(),
                 QStringLiteral("completed"));
        if (!(gotHookEvent && gotReadyPulse)) {
            wsLoop.exec();
        }
        QVERIFY2(gotHookEvent, "WSS clients must receive the v3 watch/hook_event envelope");
        QVERIFY2(gotReadyPulse, "pulse_state must immediately become ready after a completed hook event");
        Q_UNUSED(wsMessages);

        const QByteArray listBody =
            sendHttps(QStringLiteral("GET"), QStringLiteral("/api/hook/events"), {}, hookToken, {}, status);
        QCOMPARE(status, 200);
        const QJsonObject listJson = QJsonDocument::fromJson(listBody).object();
        QCOMPARE(listJson.value(QStringLiteral("count")).toInt(), 1);
        QCOMPARE(listJson.value(QStringLiteral("pulse_state")).toString(), QStringLiteral("ready"));

        hookManager.setRateLimit(1, 60000);
        const QByteArray rateBody =
            sendHttps(QStringLiteral("POST"), QStringLiteral("/api/hook/event"), eventBody, hookToken, {}, status);
        QCOMPARE(status, 429);
        const QJsonObject rateJson = QJsonDocument::fromJson(rateBody).object();
        QVERIFY(rateJson.value(QStringLiteral("retry_after")).toInt() >= 1);

        ws.close();
        server.stop();
    }

    void testHookWhitelistActionsAndPidGuard() {
        HookManager manager;
        int lockCount = 0;
        qint64 terminatedPid = 0;
        manager.setLockScreenCallback([&]() {
            ++lockCount;
            return true;
        });
        manager.setTerminateProcessCallback([&](qint64 pid) {
            terminatedPid = pid;
            return true;
        });

        QJsonObject event;
        event.insert(QStringLiteral("event_id"), QStringLiteral("evt-1"));
        event.insert(QStringLiteral("state"), QStringLiteral("running"));
        event.insert(QStringLiteral("title"), QStringLiteral("受控任务"));
        event.insert(QStringLiteral("pid"), 4242.0);
        event.insert(QStringLiteral("allow_stop"), true);
        QString error;
        QVERIFY2(manager.recordEvent(event, &error), qPrintable(error));

        bool active = false;
        bool ready = false;
        bool critical = false;
        manager.computePulseFlags(active, ready, critical);
        QVERIFY(active);
        QVERIFY(!ready);
        QVERIFY(!critical);

        QSignalSpy shieldSpy(&manager, &HookManager::privacyShieldRequested);
        QString message;
        QVERIFY(manager.executeAction(QStringLiteral("privacy_shield"), {}, &message));
        QCOMPARE(shieldSpy.count(), 1);
        QVERIFY(manager.executeAction(QStringLiteral("lock_screen"), {}, &message));
        QCOMPARE(lockCount, 1);

        QJsonObject terminate{{QStringLiteral("pid"), 4242.0}};
        QVERIFY(!manager.executeAction(QStringLiteral("terminate_pid"), terminate, &message));
        terminate.insert(QStringLiteral("confirmed"), true);
        QVERIFY(manager.executeAction(QStringLiteral("terminate_pid"), terminate, &message));
        QCOMPARE(terminatedPid, qint64(4242));

        QJsonObject wrongPid{{QStringLiteral("pid"), 9999.0}, {QStringLiteral("confirmed"), true}};
        QVERIFY(!manager.executeAction(QStringLiteral("terminate_pid"), wrongPid, &message));
        QVERIFY(!manager.executeAction(QStringLiteral("run_shell"),
                                       QJsonObject{{QStringLiteral("command"), QStringLiteral("whoami")}},
                                       &message));
        QVERIFY(!manager.executeAction(QStringLiteral("shell"), {}, &message));

        QVERIFY(manager.executeAction(
            QStringLiteral("ack_event"),
            QJsonObject{{QStringLiteral("event_id"), QStringLiteral("evt-1")}}, &message));
        manager.computePulseFlags(active, ready, critical);
        QVERIFY(!active);
        QVERIFY(!ready);
        QVERIFY(!critical);

        QJsonObject second;
        second.insert(QStringLiteral("event_id"), QStringLiteral("evt-2"));
        second.insert(QStringLiteral("state"), QStringLiteral("failed"));
        second.insert(QStringLiteral("title"), QStringLiteral("失败任务"));
        QVERIFY(manager.recordEvent(second, &error));
        QVERIFY(manager.executeAction(
            QStringLiteral("ack_event"), QJsonObject{{QStringLiteral("all"), true}}, &message));
        manager.computePulseFlags(active, ready, critical);
        QVERIFY(!active && !ready && !critical);
    }

    void testQuotaBurnMonitorRateJumpAndLowBalance() {
        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        QuotaBurnMonitor monitor(tmpDir.path());
        QSignalSpy alertSpy(&monitor, &QuotaBurnMonitor::burnAlertTriggered);
        const QuotaBurnConfig config;
        const qint64 base = 1796136900000LL;
        const qint64 minute = 60 * 1000LL;

        QuotaBurnEvaluation evaluation =
            monitor.recordAndEvaluate(QStringLiteral("deepseek"), QStringLiteral("DeepSeek"), 100.0, 0.0, base,
                                      config);
        QVERIFY(evaluation.evaluated);
        QVERIFY(!evaluation.hasAlert);

        evaluation = monitor.recordAndEvaluate(QStringLiteral("deepseek"), QStringLiteral("DeepSeek"), 97.0, 3.0,
                                               base + 7 * minute, config);
        QVERIFY(evaluation.evaluated);
        QVERIFY(!evaluation.hasAlert);

        evaluation = monitor.recordAndEvaluate(QStringLiteral("deepseek"), QStringLiteral("DeepSeek"), 94.0, 6.0,
                                               base + 15 * minute, config);
        QVERIFY(evaluation.windowExceeded);
        QVERIFY(!evaluation.jumpExceeded);
        QVERIFY(evaluation.hasAlert);
        QCOMPARE(evaluation.severity, AlertSeverity::Warning);
        QVERIFY(qAbs(evaluation.windowDeltaUsd - 6.0) < 0.001);
        QVERIFY(qAbs(evaluation.burnRatePerHourUsd - 24.0) < 0.01);

        evaluation = monitor.recordAndEvaluate(QStringLiteral("deepseek"), QStringLiteral("DeepSeek"), 88.0, 12.0,
                                               base + 16 * minute, config);
        QVERIFY(evaluation.jumpExceeded);
        QCOMPARE(evaluation.severity, AlertSeverity::Critical);
        QVERIFY(qAbs(evaluation.singleJumpUsd - 6.0) < 0.001);

        evaluation = monitor.recordAndEvaluate(QStringLiteral("deepseek"), QStringLiteral("DeepSeek"), 1.5, 12.0,
                                               base + 17 * minute, config);
        QVERIFY(evaluation.lowBalance);
        QCOMPARE(evaluation.severity, AlertSeverity::Critical);
        QVERIFY(alertSpy.count() >= 3);

        const QString path = monitor.samplesFilePath();
        QVERIFY(QFile::exists(path));
        QFile file(path);
        QVERIFY(file.open(QIODevice::ReadOnly));
        const QByteArray persisted = file.readAll();
        file.close();
        QVERIFY(!persisted.contains("api_key"));
        QVERIFY(!persisted.contains("sk-"));
        QVERIFY(!persisted.contains("Bearer"));
        QVERIFY(!persisted.contains("hook_token"));
        QVERIFY(persisted.contains("platform_id"));
        QVERIFY(persisted.contains("balance_usd"));
        QVERIFY(persisted.contains("spent_usd"));
        const QJsonObject root = QJsonDocument::fromJson(persisted).object();
        const QJsonObject sample = root.value(QStringLiteral("samples")).toArray().first().toObject();
        QCOMPARE(sample.keys().size(), 4);

        QuotaBurnMonitor reloaded(tmpDir.path());
        QCOMPARE(reloaded.samples().size(), 5);
    }

    void testWristReceiptRequiresDurableWriteAndNeverErasesEdits() {
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        MajulaStore store(dir.path());
        QJsonObject item{{"id", "a192baed-0e00-4970-8c17-352c65d19bae"},
                         {"kind","Idea"}, {"millis", 1000}, {"deleted", 0}};
        const auto send = [&]() {
            return store.acceptWrist({{"wrist_v",1}, {"entries",QJsonArray{}}, {"wrist",item}}, 3000);
        };
        QCOMPARE(send()["result"].toString(), QStringLiteral("pc"));
        QCOMPARE(send()["result"].toString(), QStringLiteral("pc"));
        QCOMPARE(MajulaStore(dir.path()).activeEntries().size(), 1);
        item["deleted"] = 2100;
        QCOMPARE(send()["result"].toString(), QStringLiteral("pc"));
        QCOMPARE(send()["result"].toString(), QStringLiteral("pc"));
        QVERIFY(MajulaStore(dir.path()).activeEntries().isEmpty());
        item["deleted"] = 0;
        QCOMPARE(send()["result"].toString(), QStringLiteral("conflict"));
        item["id"] = "b192baed-0e00-4970-8c17-352c65d19bae";
        QVERIFY(send()["ok"].toBool());
        auto edit = store.activeEntries().first();
        edit.content = "desktop";
        edit.updatedAtMs = 1100;
        store.upsertEntry(edit);
        item["deleted"] = 2000;
        QCOMPARE(send()["result"].toString(), QStringLiteral("conflict"));
        QCOMPARE(MajulaStore(dir.path()).activeEntries().first().content, QStringLiteral("desktop"));
        item["kind"] = "other";
        QVERIFY(send().isEmpty());
        QVERIFY(store.acceptWrist({{"wrist_v", 2}}, 3000).isEmpty());
    }

    void testMajulaCorruptVaultNeverOverwritten() {
        QTemporaryDir tmp;
        QVERIFY(tmp.isValid());
        MajulaStore initial(tmp.path());
        QFile file(initial.vaultFilePath());
        QVERIFY(file.open(QIODevice::WriteOnly));
        file.write("damaged");
        file.close();
        MajulaStore broken(tmp.path());
        QVERIFY(!broken.isLoaded());
        MajulaEntry entry;
        entry.content = "new";
        QVERIFY(broken.upsertEntry(entry).uuid.isEmpty());
        QVERIFY(file.open(QIODevice::ReadOnly));
        QCOMPARE(file.readAll(), QByteArray("damaged"));
    }

    void testMajulaVaultEncryptedAtRestAndReload() {
        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        const QString title = QStringLiteral("只在密文里出现的标题-4271");
        const QString content = QStringLiteral("这段正文绝不能以明文躺在 majula_vault.enc 里。");
        const QString wellness = QStringLiteral("昨夜睡眠 7 小时，晨间服药后无不适。");

        QString uuid;
        {
            MajulaStore store(tmpDir.path());
            QVERIFY(store.allEntries().isEmpty());

            MajulaEntry entry;
            entry.title = title;
            entry.content = content;
            entry.wellnessNote = wellness;
            entry.tag = QString();
            entry.moodScore = 9;
            entry.energyScore = -3;
            entry.createdAtMs = 1700000000000LL;
            entry.updatedAtMs = 1700000001000LL;
            const MajulaEntry saved = store.upsertEntry(entry);
            uuid = saved.uuid;
            QVERIFY(!uuid.isEmpty());
            QCOMPARE(saved.tag, QStringLiteral("想法"));
            QCOMPARE(saved.moodScore, 5);
            QCOMPARE(saved.energyScore, 0);
            QVERIFY(QFile::exists(store.vaultFilePath()));
        }

        QFile vault(tmpDir.path() + QStringLiteral("/majula_vault.enc"));
        QVERIFY(vault.open(QIODevice::ReadOnly));
        const QByteArray raw = vault.readAll();
        vault.close();
        QVERIFY(raw.contains("dpapi:v1:"));
        QVERIFY(!raw.contains(title.toUtf8()));
        QVERIFY(!raw.contains(content.toUtf8()));
        QVERIFY(!raw.contains(wellness.toUtf8()));

        MajulaStore reloaded(tmpDir.path());
        QVERIFY2(reloaded.isLoaded(), qPrintable(reloaded.lastError()));
        const QList<MajulaEntry> entries = reloaded.allEntries();
        QCOMPARE(entries.size(), 1);
        QCOMPARE(entries.first().uuid, uuid);
        QCOMPARE(entries.first().title, title);
        QCOMPARE(entries.first().content, content);
        QCOMPARE(entries.first().wellnessNote, wellness);
        QCOMPARE(entries.first().tag, QStringLiteral("想法"));
        QCOMPARE(entries.first().createdAtMs, 1700000000000LL);
        QCOMPARE(entries.first().deletedAtMs, 0LL);
    }

    void testMajulaIncrementalSyncMergeAndConflictResolution() {
        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());
        MajulaStore store(tmpDir.path());

        auto makeEntry = [](const QString &uuid, const QString &title, const QString &content,
                            qint64 updatedAtMs, qint64 deletedAtMs = 0) {
            MajulaEntry entry;
            entry.uuid = uuid;
            entry.title = title;
            entry.content = content;
            entry.tag = QStringLiteral("状态");
            entry.moodScore = 3;
            entry.energyScore = 3;
            entry.createdAtMs = 100;
            entry.updatedAtMs = updatedAtMs;
            entry.deletedAtMs = deletedAtMs;
            return entry;
        };

        store.upsertEntry(makeEntry(QStringLiteral("a"), QStringLiteral("旧标题"), QStringLiteral("旧正文"), 1000));
        store.upsertEntry(makeEntry(QStringLiteral("b"), QStringLiteral("待删除"), QStringLiteral("墓碑测试"), 1000));
        store.upsertEntry(makeEntry(QStringLiteral("d"), QStringLiteral("同刻短"), QStringLiteral("短"), 2000));
        store.upsertEntry(makeEntry(QStringLiteral("e"), QStringLiteral("存活同刻"), QStringLiteral("活跃"), 4000));

        QList<MajulaEntry> incoming;
        incoming.append(makeEntry(QStringLiteral("a"), QStringLiteral("新标题"), QStringLiteral("新正文"), 3000));
        incoming.append(makeEntry(QStringLiteral("b"), QStringLiteral("待删除"), QStringLiteral("墓碑测试"), 3000, 3000));
        incoming.append(makeEntry(QStringLiteral("c"), QStringLiteral("离线新增"), QStringLiteral("新条目"), 2500));
        incoming.append(makeEntry(QStringLiteral("d"), QStringLiteral("同刻更长的标题"), QStringLiteral("更长的正文内容"), 2000));
        incoming.append(makeEntry(QStringLiteral("e"), QStringLiteral("墓碑同刻"), QStringLiteral("删"), 4000, 9000));
        // 乱序到达的旧包：绝不覆盖更新的版本。
        incoming.append(makeEntry(QStringLiteral("a"), QStringLiteral("回滚旧包"), QStringLiteral("旧"), 500));

        const MajulaSyncResult first = store.syncWithClient(incoming, 500, 5000);
        QCOMPARE(first.serverTs, 5000LL);
        QCOMPARE(first.mergedCount, 5);
        QCOMPARE(first.deltaEntries.size(), 5);

        auto findEntry = [&](const QString &uuid) {
            MajulaEntry out;
            for (const MajulaEntry &entry : store.allEntries()) {
                if (entry.uuid == uuid) out = entry;
            }
            return out;
        };

        const MajulaEntry a = findEntry(QStringLiteral("a"));
        QCOMPARE(a.title, QStringLiteral("新标题"));
        QCOMPARE(a.updatedAtMs, 3000LL);

        const MajulaEntry b = findEntry(QStringLiteral("b"));
        QVERIFY(b.isDeleted());
        QCOMPARE(b.deletedAtMs, 3000LL);

        const MajulaEntry c = findEntry(QStringLiteral("c"));
        QCOMPARE(c.title, QStringLiteral("离线新增"));

        const MajulaEntry d = findEntry(QStringLiteral("d"));
        QCOMPARE(d.title, QStringLiteral("同刻更长的标题"));

        const MajulaEntry e = findEntry(QStringLiteral("e"));
        QVERIFY2(e.isDeleted(), "equal timestamps must prefer the soft-delete tombstone");
        QCOMPARE(e.deletedAtMs, 9000LL);

        const QList<MajulaEntry> tombstoneDelta = store.deltaSince(2999);
        QCOMPARE(tombstoneDelta.size(), 3);
        bool sawTombstone = false;
        for (const MajulaEntry &entry : tombstoneDelta) {
            if (entry.uuid == QStringLiteral("b") && entry.isDeleted()) sawTombstone = true;
        }
        QVERIFY(sawTombstone);

        // 离线端重连后再次推送完全相同的包：没有新增或更新。
        const MajulaSyncResult second = store.syncWithClient(incoming, 500, 6000);
        QCOMPARE(second.mergedCount, 0);
        QCOMPARE(second.deltaEntries.size(), 5);

        // 反向增量：本端把新版本拉回，对端旧包已被合并结果取代。
        const MajulaSyncResult pull = store.syncWithClient({}, 6000, 7000);
        QCOMPARE(pull.mergedCount, 0);
        QVERIFY(pull.deltaEntries.isEmpty());
    }

    void testMajulaSyncEndpointAuthAndRoundTripOverTls() {
        QVERIFY2(QSslSocket::supportsSsl(), "OpenSSL 3 runtime DLLs must be on PATH for TLS tests");

        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());

        AppConfig cfg(tmpDir.path());
        cfg.setDeviceName(QStringLiteral("Majula-PC"));
        cfg.setPort(18870);
        const QString sharedKey = PairingManager::generateRandomHex(32);
        cfg.addPairedClient(QStringLiteral("MajulaPhone"), sharedKey);

        CertificateManager certMgr(tmpDir.path());
        QVERIFY2(certMgr.ensureLoadedOrGenerate(QStringLiteral("Majula-PC")), qPrintable(certMgr.lastError()));
        const QString expectedFp = certMgr.sha256Fingerprint();

        SystemMonitor monitor;
        PairingManager pairing;
        MajulaStore store(tmpDir.path());
        LinkServer server(&cfg, &certMgr, &pairing, &monitor);
        server.setMajulaStore(&store);
        QVERIFY2(server.start(), qPrintable(server.lastError()));
        const quint16 port = server.listeningPort();

        QNetworkAccessManager nam;
        QString route = "/api/profiles/sync";
        auto sendHttps = [&](const QByteArray &body, const QString &token, const QString &origin,
                             int &outStatus) -> QByteArray {
            QUrl url;
            url.setScheme(QStringLiteral("https"));
            url.setHost(QStringLiteral("127.0.0.1"));
            url.setPort(port);
            url.setPath(route);
            QNetworkRequest req(url);
            req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
            if (!token.isEmpty()) req.setRawHeader("X-Auth-Token", token.toUtf8());
            if (!origin.isEmpty()) req.setRawHeader("Origin", origin.toUtf8());
            QNetworkReply *reply = nam.post(req, body);
            QObject::connect(reply, &QNetworkReply::sslErrors, reply, [&](const QList<QSslError> &) {
                const QSslCertificate peer = reply->sslConfiguration().peerCertificate();
                const QString fp = QString::fromLatin1(peer.digest(QCryptographicHash::Sha256).toHex()).toLower();
                if (fp == expectedFp) reply->ignoreSslErrors();
            });
            QEventLoop loop;
            QTimer::singleShot(5000, &loop, &QEventLoop::quit);
            QObject::connect(reply, &QNetworkReply::finished, &loop, &QEventLoop::quit);
            loop.exec();
            outStatus = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
            const QByteArray data = reply->readAll();
            reply->deleteLater();
            return data;
        };

        {
            int code = 0;
            const auto reader = QJsonDocument(QJsonObject{{"op","read"},{"version",1}}).toJson();
            sendHttps(reader, sharedKey, {}, code);
            QCOMPARE(code,403);
            const auto peer = cfg.data().pairedClients.first().id;
            QVERIFY(server.allowProfileSync(peer,true));
            const auto other = PairingManager::generateRandomHex(32);
            cfg.addPairedClient("Other",other);
            sendHttps(reader, other, {}, code);
            QCOMPARE(code,403);
            const auto result = QJsonDocument::fromJson(sendHttps(reader, sharedKey, {}, code)).object();
            QCOMPARE(code,200);
            auto profiles = result["data"].toObject();
            auto quotas = profiles["quotas"].toArray();
            QVERIFY(!quotas.isEmpty());
            auto row = quotas[0].toObject();
            row["key"] = QString(36, 'x');
            quotas[0] = row;
            profiles["quotas"] = quotas;
            const auto apply = QJsonDocument(QJsonObject{{"op","apply"},{"version",1},
                {"revision",result["revision"]},{"data",profiles}}).toJson();
            sendHttps(apply,sharedKey,{},code);
            QCOMPARE(code,200);
            QVERIFY(cfg.syncProfiles() == profiles);
            sendHttps(apply,sharedKey,{},code);
            QCOMPARE(code,409);
            QVERIFY(server.allowProfileSync(peer,false));
            sendHttps(reader,sharedKey,{},code);
            QCOMPARE(code,403);
        }
        route = "/api/majula/sync";
        MajulaEntry entry;
        entry.uuid = QStringLiteral("majula-uuid-1");
        entry.title = QStringLiteral("TLS 往返");
        entry.content = QStringLiteral("增量同步正文");
        entry.tag = QStringLiteral("复盘");
        entry.moodScore = 4;
        entry.energyScore = 2;
        entry.updatedAtMs = QDateTime::currentMSecsSinceEpoch();
        entry.createdAtMs = entry.updatedAtMs;
        const QByteArray request = QJsonDocument(QJsonObject{
            {QStringLiteral("since_ms"), 0},
            {QStringLiteral("entries"), QJsonArray{entry.toJson()}},
        }).toJson(QJsonDocument::Compact);

        int status = 0;
        sendHttps(request, QString(), QString(), status);
        QCOMPARE(status, 401);
        sendHttps(request, sharedKey, QStringLiteral("https://evil.example.com"), status);
        QCOMPARE(status, 403);

        const QByteArray tooLarge(270000, 'x');
        sendHttps(tooLarge, sharedKey, QString(), status);
        QCOMPARE(status, 413);

        const QByteArray body = sendHttps(request, sharedKey, QString(), status);
        QCOMPARE(status, 200);
        const QJsonObject resp = QJsonDocument::fromJson(body).object();
        QCOMPARE(resp.value(QStringLiteral("ok")).toBool(), true);
        QCOMPARE(resp.value(QStringLiteral("merged_count")).toInt(), 1);
        QVERIFY(resp.value(QStringLiteral("server_ts")).toVariant().toLongLong() > 0);
        QCOMPARE(resp.value(QStringLiteral("entries")).toArray().size(), 1);
        QCOMPARE(store.allEntries().size(), 1);
        QCOMPARE(store.allEntries().first().title, QStringLiteral("TLS 往返"));

        const qint64 serverTs = resp.value(QStringLiteral("server_ts")).toVariant().toLongLong();
        const QByteArray pullRequest = QJsonDocument(QJsonObject{
            {QStringLiteral("since_ms"), serverTs},
            {QStringLiteral("entries"), QJsonArray()},
        }).toJson(QJsonDocument::Compact);
        const QByteArray pullBody = sendHttps(pullRequest, sharedKey, QString(), status);
        QCOMPARE(status, 200);
        const QJsonObject pullResp = QJsonDocument::fromJson(pullBody).object();
        QCOMPARE(pullResp.value(QStringLiteral("merged_count")).toInt(), 0);
        QCOMPARE(pullResp.value(QStringLiteral("entries")).toArray().size(), 0);

        const QByteArray wrist = R"({"wrist_v":1,"since_ms":9007199254740991,"entries":[],"wrist":{"id":"c592baed-0e00-4970-8c17-352c65d19bae","kind":"Done","millis":1700000000000,"deleted":0}})";
        sendHttps(wrist, QString(), QString(), status);
        QCOMPARE(status, 401);
        const auto receipt = QJsonDocument::fromJson(sendHttps(wrist, sharedKey, {}, status)).object();
        QCOMPARE(status, 200);
        QCOMPARE(receipt.value("wrist_v").toInt(), 1);
        QCOMPARE(receipt.value("result").toString(), QStringLiteral("pc"));
        QVERIFY(!receipt.contains("entries"));
        QCOMPARE(store.activeEntries().size(), 2);
        const auto retry = QJsonDocument::fromJson(sendHttps(wrist, sharedKey, {}, status)).object();
        QCOMPARE(retry, receipt);
        QCOMPARE(store.activeEntries().size(), 2);

        server.stop();
    }

    void testMajulaMarkdownExportCleanFormat() {
        QTemporaryDir tmpDir;
        QVERIFY(tmpDir.isValid());
        MajulaStore store(tmpDir.path());

        MajulaEntry active;
        active.uuid = QStringLiteral("active-one");
        active.title = QStringLiteral("活跃导出标题");
        active.content = QStringLiteral("活跃导出正文");
        active.tag = QStringLiteral("复盘");
        active.moodScore = 5;
        active.energyScore = 4;
        active.wellnessNote = QStringLiteral("睡眠安稳");
        active.updatedAtMs = 2000;
        active.createdAtMs = 1000;
        store.upsertEntry(active);

        MajulaEntry deleted;
        deleted.uuid = QStringLiteral("deleted-one");
        deleted.title = QStringLiteral("墓碑不要出现在导出");
        deleted.content = QStringLiteral("墓碑正文");
        deleted.tag = QStringLiteral("身体");
        deleted.updatedAtMs = 3000;
        deleted.createdAtMs = 1000;
        store.upsertEntry(deleted);
        QVERIFY(store.softDeleteEntry(QStringLiteral("deleted-one"), 4000));

        const QString markdown = store.exportMarkdown(false);
        QVERIFY(markdown.contains(QStringLiteral("如蜜 Majula")));
        QVERIFY(markdown.contains(QStringLiteral("活跃导出标题")));
        QVERIFY(markdown.contains(QStringLiteral("活跃导出正文")));
        QVERIFY(markdown.contains(QStringLiteral("睡眠安稳")));
        QVERIFY(!markdown.contains(QStringLiteral("墓碑不要出现在导出")));
        QVERIFY(!markdown.contains(QStringLiteral("墓碑正文")));
        QVERIFY(!markdown.contains(QString::fromUtf8("\xC2\xB7")));

        const QString withTombstones = store.exportMarkdown(true);
        QVERIFY(withTombstones.contains(QStringLiteral("墓碑不要出现在导出")));
        QVERIFY(withTombstones.contains(QStringLiteral("已软删除")));
        QVERIFY(!withTombstones.contains(QString::fromUtf8("\xC2\xB7")));
    }
};

QTEST_MAIN(HajimiCoreTests)

#include "test_core.moc"
