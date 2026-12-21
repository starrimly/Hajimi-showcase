cmake_minimum_required(VERSION 3.21)
project(HajimiDesktop VERSION 1.0.0 LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_AUTOMOC ON)
set(CMAKE_AUTORCC ON)

find_package(Qt6 6.5 REQUIRED COMPONENTS Core Gui Widgets Network WebSockets Test)

# Core library shared by both the desktop app and QtTest unit/integration tests
add_library(hajimi_core STATIC
    src/core/RelayEnvelope.h
    src/core/RelayEnvelope.cpp
    src/core/StatusPage.h
    src/core/StatusPage.cpp
    src/core/AppConfig.h
    src/core/AppConfig.cpp
    src/core/PulseProtocol.h
    src/core/PrivacyMask.h
    src/core/PrivacyMask.cpp
    src/core/AlertManager.h
    src/core/AlertManager.cpp
    src/core/SecureSecretStore.h
    src/core/SecureSecretStore.cpp
    src/core/MajulaStore.h
    src/core/MajulaStore.cpp
    src/core/CertificateManager.h
    src/core/CertificateManager.cpp
    src/core/QrCodeGenerator.h
    src/core/QrCodeGenerator.cpp
    src/core/SystemMonitor.h
    src/core/SystemMonitor.cpp
    src/core/PairingManager.h
    src/core/PairingManager.cpp
    src/core/LanAddressResolver.h
    src/core/LanAddressResolver.cpp
    src/core/LanDiscoveryService.h
    src/core/LanDiscoveryService.cpp
    src/core/LinkServer.h
    src/core/LinkServer.cpp
    src/core/KindleClippingsParser.h
    src/core/KindleClippingsParser.cpp
    src/core/SyncUriBuilder.h
    src/core/SyncUriBuilder.cpp
    src/core/NotionClient.h
    src/core/NotionClient.cpp
    src/core/QuotaService.h
    src/core/QuotaService.cpp
    src/core/HookManager.h
    src/core/HookManager.cpp
    src/core/QuotaBurnMonitor.h
    src/core/QuotaBurnMonitor.cpp
    src/core/VpsProbeService.h
    src/core/VpsProbeService.cpp
)

target_include_directories(hajimi_core PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/src)
target_link_libraries(hajimi_core PUBLIC
    Qt6::Core
    Qt6::Gui
    Qt6::Network
)
if(WIN32)
    target_link_libraries(hajimi_core PUBLIC bcrypt ws2_32 iphlpapi crypt32 user32)
endif()

# Desktop GUI executable
set(APP_SOURCES
    src/main.cpp
    src/core/MaintenanceBridge.h
    src/core/MaintenanceBridge.cpp
    src/modules/MaintenanceModule.h
    src/modules/MaintenanceModule.cpp
    src/modules/MaintenanceTools.h
    src/modules/MaintenanceTools.cpp
    src/ui/RemoteEvents.h
    src/ui/RemoteEvents.cpp
    src/ui/StatusPageCard.h
    src/ui/StatusPageCard.cpp
    src/ui/PaperTheme.h
    src/ui/PaperTheme.cpp
    src/ui/Md3Widgets.h
    src/ui/Md3Widgets.cpp
    src/ui/NavIcons.h
    src/ui/NavIcons.cpp
    src/ui/QrCodeWidget.h
    src/ui/QrCodeWidget.cpp
    src/ui/QrDialog.h
    src/ui/QrDialog.cpp
    src/ui/TrayController.h
    src/ui/TrayController.cpp
    src/ui/AlertPopupWindow.h
    src/ui/AlertPopupWindow.cpp
    src/ui/AlertHistoryDialog.h
    src/ui/AlertHistoryDialog.cpp
    src/ui/DesktopControls.cpp
    src/ui/DesktopControls.h
    src/ui/MainWindow.h
    src/ui/MainWindow.cpp
    src/modules/IModule.h
    src/modules/ModuleRegistry.h
    src/modules/ModuleRegistry.cpp
    src/modules/LinkOverviewModule.h
    src/modules/LinkOverviewModule.cpp
    src/modules/ClipboardModule.h
    src/modules/ClipboardModule.cpp
    src/modules/RumiSyncModule.h
    src/modules/RumiSyncModule.cpp
    src/modules/KindleModule.h
    src/modules/KindleModule.cpp
    src/modules/QuotaBoardModule.h
    src/modules/QuotaBoardModule.cpp
    src/modules/ThermalModule.h
    src/modules/ThermalModule.cpp
    src/modules/NodesModule.h
    src/modules/NodesModule.cpp
    resources.qrc
)

if(WIN32)
    list(APPEND APP_SOURCES hajimi_desktop.rc)
    set_source_files_properties(hajimi_desktop.rc PROPERTIES
        OBJECT_DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/assets/icons/hajimi.ico")
endif()

add_executable(HajimiDesktop WIN32 ${APP_SOURCES})
target_link_libraries(HajimiDesktop PRIVATE
    hajimi_core
    Qt6::Widgets
)
if(WIN32)
    target_link_libraries(HajimiDesktop PRIVATE dwmapi)
endif()

# Automated unit & TLS/WSS integration tests
enable_testing()
add_executable(hajimi_core_tests
    tests/test_core.cpp
    src/ui/PaperTheme.h
    src/ui/PaperTheme.cpp
    src/ui/NavIcons.h
    src/ui/NavIcons.cpp
    src/ui/Md3Widgets.h
    src/ui/Md3Widgets.cpp
    src/ui/AlertPopupWindow.h
    src/ui/AlertPopupWindow.cpp
    src/ui/AlertHistoryDialog.h
    src/ui/AlertHistoryDialog.cpp
)
target_link_libraries(hajimi_core_tests PRIVATE
    hajimi_core
    Qt6::Test
    Qt6::WebSockets
    Qt6::Widgets
)
if(WIN32)
    # PaperTheme::applyNativeTitleBar uses DwmSetWindowAttribute.
    target_link_libraries(hajimi_core_tests PRIVATE dwmapi)
endif()
add_test(NAME hajimi_core_tests COMMAND hajimi_core_tests -o -,txt -o hajimi-tests.txt,txt)
if(WIN32)
    file(MAKE_DIRECTORY "${CMAKE_CURRENT_BINARY_DIR}/test-tmp")
    set_tests_properties(hajimi_core_tests PROPERTIES
        ENVIRONMENT "TMP=${CMAKE_CURRENT_BINARY_DIR}/test-tmp;TEMP=${CMAKE_CURRENT_BINARY_DIR}/test-tmp")
endif()
