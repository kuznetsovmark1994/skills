#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <appmodel.h>
#include <fwpmu.h>
#include <iphlpapi.h>
#include <userenv.h>
#include <array>
#include <cstdint>
#include <cwchar>
#include <fstream>
#include <iostream>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
constexpr UINT16 proxyPort = 18080;
constexpr UINT16 secondaryPort = 18081;
constexpr UINT16 tertiaryPort = 18082;
constexpr UINT32 loopback = 0x7f000001;
constexpr GUID policyLayer = {0x48d778cb, 0xd3b7, 0x45c4, {0x91, 0x18, 0x6b, 0x4c, 0x3e, 0x08, 0xa2, 0x10}};
constexpr GUID secondaryLayer = {0x19ee084f, 0xc002, 0x472a, {0x83, 0xdb, 0x30, 0xd5, 0x4e, 0x88, 0x51, 0x7b}};
constexpr GUID secondaryTestLayer = {0xedebb810, 0x5db9, 0x4474, {0x9b, 0x82, 0x88, 0x9b, 0x4c, 0x18, 0x0c, 0xf1}};
constexpr GUID testLayer = {0xc1bebebd, 0x8543, 0x4b2c, {0xae, 0x79, 0xd5, 0x18, 0xe8, 0x61, 0x79, 0xb1}};
constexpr std::array<const wchar_t*, 14> programs{{
    L"\\google\\chrome\\application\\chrome.exe",
    L"\\app\\chatgpt.exe",
    L"\\codex.exe",
    L"\\codex-command-runner.exe",
    L"\\codex-code-mode-host.exe",
    L"\\codex-windows-sandbox-setup.exe",
    L"\\app\\claude.exe",
    L"\\claude-ssh-proxy.exe",
    L"\\claude-ssh-broker.exe",
    L"\\resources\\cowork-svc.exe",
    L"\\claude-ssh-askpass.exe",
    L"\\claude-make-data-folder.exe",
    L"\\chrome-native-host.exe",
    L"\\resources\\github-mcp\\github-mcp-server.exe"
}};
constexpr BYTE firstAdditionalApp = 6;
constexpr BYTE firstClaudeHardeningApp = 9;
constexpr BYTE claudePackageApp = static_cast<BYTE>(programs.size());
constexpr BYTE appCount = claudePackageApp + 1;
constexpr BYTE rulesPerProgram = 4;
constexpr auto claudePackage = L"Claude_pzs8sxrjxfjjc";
constexpr auto codexPackage = L"OpenAI.Codex_2p2nqsd0c76g0";
constexpr std::array<const wchar_t*, 25> secondaryPrograms{{
    L"\\google\\chrome\\application\\chrome.exe",
    L"\\google\\chrome\\application\\chrome_proxy.exe",
    L"\\chrome_pwa_launcher.exe",
    L"\\chrome_crashpad_handler.exe",
    L"\\app\\ChatGPT.exe",
    L"\\app\\Codex.exe",
    L"\\app\\resources\\codex.exe",
    L"\\app\\resources\\codex-command-runner.exe",
    L"\\app\\resources\\codex-code-mode-host.exe",
    L"\\app\\resources\\codex-windows-sandbox-setup.exe",
    L"\\app\\resources\\codex-windows-sandbox-service.exe",
    L"\\app\\resources\\plugins\\openai-bundled\\plugins\\chrome\\extension-host\\windows\\x64\\extension-host.exe",
    L"\\app\\chrome_proxy.exe",
    L"\\app\\chrome_pwa_launcher.exe",
    L"\\app\\resources\\cua_node\\bin\\node.exe",
    L"\\app\\resources\\cua_node\\bin\\node_repl.exe",
    L"\\app\\resources\\cua_node\\bin\\node_modules\\@oai\\cua\\bin\\windows\\codex-computer-use.exe",
    L"\\app\\resources\\cua_node\\bin\\node_modules\\@oai\\cua\\bin\\windows\\swift\\x64\\codex-computer-use-swift.exe",
    L"\\app\\resources\\cua_node\\bin\\node_modules\\@oai\\sky\\bin\\windows\\codex-computer-use.exe",
    L"\\app\\resources\\cua_node\\bin\\node_modules\\@oai\\sky\\bin\\windows\\swift\\x64\\codex-computer-use-swift.exe",
    L"\\codex.exe",
    L"\\codex-command-runner.exe",
    L"\\codex-code-mode-host.exe",
    L"\\codex-chrome-native-host.exe",
    L"\\codex-core-command-runner.exe"
}};
constexpr BYTE firstCodexApp = 4;
constexpr BYTE firstCodexAlias = 20;
constexpr BYTE codexPackageApp = static_cast<BYTE>(secondaryPrograms.size());
constexpr BYTE secondaryAppCount = codexPackageApp + 1;

struct ApiError : std::runtime_error {
    DWORD code;
    ApiError(const char* operation, DWORD value) : std::runtime_error(operation), code(value) {}
};

void Check(DWORD result, const char* operation) {
    if (result != ERROR_SUCCESS) throw ApiError(operation, result);
}

struct Engine {
    HANDLE handle = nullptr;
    explicit Engine(bool dynamic = false) {
        FWPM_SESSION0 session{};
        session.txnWaitTimeoutInMSec = 5000;
        session.flags = dynamic ? FWPM_SESSION_FLAG_DYNAMIC : 0;
        Check(FwpmEngineOpen0(nullptr, RPC_C_AUTHN_WINNT, nullptr, &session, &handle), "Open WFP");
    }
    ~Engine() { FwpmEngineClose0(handle); }
    Engine(const Engine&) = delete;
    Engine& operator=(const Engine&) = delete;
};

struct Transaction {
    HANDLE engine;
    bool committed = false;
    explicit Transaction(HANDLE handle) : engine(handle) {
        Check(FwpmTransactionBegin0(engine, 0), "Begin WFP transaction");
    }
    void Commit() {
        Check(FwpmTransactionCommit0(engine), "Commit WFP transaction");
        committed = true;
    }
    ~Transaction() { if (!committed) FwpmTransactionAbort0(engine); }
};

void AddSublayer(HANDLE engine, const GUID& id, bool persistent, bool allowExisting = false) {
    FWPM_SUBLAYER0 layer{};
    layer.subLayerKey = id;
    layer.displayData.name = const_cast<wchar_t*>(persistent ? L"Brain Hub - proxy only" : L"Brain Hub - proxy test");
    layer.flags = persistent ? FWPM_SUBLAYER_FLAG_PERSISTENT : 0;
    layer.weight = 0x7100;
    const DWORD result = FwpmSubLayerAdd0(engine, &layer, nullptr);
    if (allowExisting && result == static_cast<DWORD>(FWP_E_ALREADY_EXISTS)) return;
    Check(result, "Add WFP sublayer");
}

GUID RuleId(const GUID& sublayer, BYTE program, BYTE rule) {
    GUID key = sublayer;
    key.Data4[6] = program;
    key.Data4[7] = rule;
    return key;
}

FWPM_FILTER_CONDITION0 Number(const GUID& field, FWP_MATCH_TYPE match, FWP_DATA_TYPE type, UINT32 value) {
    FWPM_FILTER_CONDITION0 condition{};
    condition.fieldKey = field;
    condition.matchType = match;
    condition.conditionValue.type = type;
    switch (type) {
        case FWP_UINT8: condition.conditionValue.uint8 = static_cast<UINT8>(value); break;
        case FWP_UINT16: condition.conditionValue.uint16 = static_cast<UINT16>(value); break;
        case FWP_UINT32: condition.conditionValue.uint32 = value; break;
        default: throw std::logic_error("Unsupported number type");
    }
    return condition;
}

void AddRules(HANDLE engine, const GUID& sublayer, const FWPM_FILTER_CONDITION0& app,
              const wchar_t* identity, BYTE program, bool persistent, UINT16 port) {
    const auto notLoopback = Number(FWPM_CONDITION_IP_REMOTE_ADDRESS, FWP_MATCH_NOT_EQUAL, FWP_UINT32, loopback);
    const auto isLoopback = Number(FWPM_CONDITION_IP_REMOTE_ADDRESS, FWP_MATCH_EQUAL, FWP_UINT32, loopback);
    const auto notTcp = Number(FWPM_CONDITION_IP_PROTOCOL, FWP_MATCH_NOT_EQUAL, FWP_UINT8, IPPROTO_TCP);
    const auto isTcp = Number(FWPM_CONDITION_IP_PROTOCOL, FWP_MATCH_EQUAL, FWP_UINT8, IPPROTO_TCP);
    const auto wrongPort = Number(FWPM_CONDITION_IP_REMOTE_PORT, FWP_MATCH_NOT_EQUAL, FWP_UINT16, port);

    // The four blocks are disjoint. The only unmatched outbound tuple is IPv4 TCP to this Xray port.
    std::array<std::array<FWPM_FILTER_CONDITION0, 4>, rulesPerProgram> conditions{{
        {app, notLoopback},
        {app, isLoopback, notTcp},
        {app, isLoopback, isTcp, wrongPort},
        {app}
    }};
    constexpr std::array<UINT32, rulesPerProgram> counts = {2, 3, 4, 1};
    constexpr std::array<const wchar_t*, rulesPerProgram> descriptions = {
        L"other IPv4 address", L"non-TCP on loopback", L"other TCP port on loopback", L"IPv6"
    };

    for (BYTE rule = 0; rule < rulesPerProgram; ++rule) {
        std::wstring name = std::wstring(L"Brain Hub proxy only: ") + identity + L" / " + descriptions[rule];
        FWPM_FILTER0 filter{};
        if (persistent) filter.filterKey = RuleId(sublayer, program, rule);
        filter.displayData.name = &name[0];
        filter.flags = persistent ? FWPM_FILTER_FLAG_PERSISTENT : 0;
        filter.layerKey = rule == 3 ? FWPM_LAYER_ALE_AUTH_CONNECT_V6 : FWPM_LAYER_ALE_AUTH_CONNECT_V4;
        filter.subLayerKey = sublayer;
        filter.numFilterConditions = counts[rule];
        filter.filterCondition = conditions[rule].data();
        filter.action.type = FWP_ACTION_BLOCK;
        Check(FwpmFilterAdd0(engine, &filter, nullptr, nullptr), "Add WFP block filter");
    }
}

void AddPathRules(HANDLE engine, const GUID& sublayer, const wchar_t* suffix, BYTE program,
                  bool persistent, UINT16 port = proxyPort) {
    // WFP stores a lower-case device path. FWP_MATCH_PREFIX compares the end of that string.
    FWP_BYTE_BLOB blob{};
    blob.size = static_cast<UINT32>((std::wcslen(suffix) + 1) * sizeof(wchar_t));
    blob.data = reinterpret_cast<UINT8*>(const_cast<wchar_t*>(suffix));
    FWPM_FILTER_CONDITION0 app{};
    app.fieldKey = FWPM_CONDITION_ALE_APP_ID;
    app.matchType = FWP_MATCH_PREFIX;
    app.conditionValue.type = FWP_BYTE_BLOB_TYPE;
    app.conditionValue.byteBlob = &blob;
    AddRules(engine, sublayer, app, suffix, program, persistent, port);
}

bool AddExactPathRules(HANDLE engine, const GUID& sublayer, const std::wstring& path, BYTE program,
                       bool persistent) {
    if (GetFileAttributesW(path.c_str()) == INVALID_FILE_ATTRIBUTES) return false;
    FWP_BYTE_BLOB* blob = nullptr;
    Check(FwpmGetAppIdFromFileName0(path.c_str(), &blob), "Resolve application identity");
    const auto release = [](FWP_BYTE_BLOB* value) { FwpmFreeMemory0(reinterpret_cast<void**>(&value)); };
    const std::unique_ptr<FWP_BYTE_BLOB, decltype(release)> owned(blob, release);
    FWPM_FILTER_CONDITION0 app{};
    app.fieldKey = FWPM_CONDITION_ALE_APP_ID;
    app.matchType = FWP_MATCH_EQUAL;
    app.conditionValue.type = FWP_BYTE_BLOB_TYPE;
    app.conditionValue.byteBlob = blob;
    AddRules(engine, sublayer, app, secondaryPrograms[program], program, persistent, secondaryPort);
    return true;
}

void AddChromeRules(HANDLE engine, const GUID& sublayer, BYTE program, bool persistent) {
    const wchar_t* suffix = secondaryPrograms[program];
    for (const auto* variable : {L"ProgramFiles", L"ProgramFiles(x86)", L"LOCALAPPDATA"}) {
        std::array<wchar_t, 32768> root{};
        const DWORD length = GetEnvironmentVariableW(variable, root.data(), static_cast<DWORD>(root.size()));
        if (!length || length >= root.size()) continue;
        const std::wstring path = std::wstring(root.data(), length) + suffix;
        if (AddExactPathRules(engine, sublayer, path, program, persistent)) return;
    }
    AddPathRules(engine, sublayer, suffix, program, persistent, secondaryPort);
}

std::wstring CodexPackageRoot() {
    UINT32 count = 0, length = 0;
    const LONG query = GetPackagesByPackageFamily(codexPackage, &count, nullptr, &length, nullptr);
    if (query != ERROR_INSUFFICIENT_BUFFER || count != 1)
        throw std::runtime_error("Expected one registered Codex desktop package.");
    std::vector<PWSTR> names(count);
    std::vector<wchar_t> buffer(length);
    Check(GetPackagesByPackageFamily(codexPackage, &count, names.data(), &length, buffer.data()),
          "Read Codex package registration");
    UINT32 pathLength = 0;
    const LONG size = GetPackagePathByFullName(names[0], &pathLength, nullptr);
    if (size != ERROR_INSUFFICIENT_BUFFER) throw ApiError("Read Codex package path size", size);
    std::vector<wchar_t> path(pathLength);
    Check(GetPackagePathByFullName(names[0], &pathLength, path.data()), "Read Codex package path");
    return path.data();
}

void AddPackageRules(HANDLE engine, const GUID& sublayer, const wchar_t* family, BYTE program, UINT16 port,
                     bool persistent = true) {
    PSID sid = nullptr;
    const HRESULT result = DeriveAppContainerSidFromAppContainerName(family, &sid);
    if (FAILED(result)) throw ApiError("Derive package SID", static_cast<DWORD>(result));
    const std::unique_ptr<void, decltype(&FreeSid)> ownedSid(sid, FreeSid);
    FWPM_FILTER_CONDITION0 app{};
    app.fieldKey = FWPM_CONDITION_ALE_PACKAGE_ID;
    app.matchType = FWP_MATCH_EQUAL;
    app.conditionValue.type = FWP_SID;
    app.conditionValue.sid = static_cast<SID*>(sid);
    AddRules(engine, sublayer, app, family, program, persistent, port);
}

void RemoveRules(HANDLE engine, const GUID& sublayer, BYTE firstApp, BYTE end) {
    for (BYTE app = firstApp; app < end; ++app) {
        for (BYTE rule = 0; rule < rulesPerProgram; ++rule) {
            const GUID id = RuleId(sublayer, app, rule);
            const DWORD result = FwpmFilterDeleteByKey0(engine, &id);
            if (result != static_cast<DWORD>(FWP_E_FILTER_NOT_FOUND)) Check(result, "Delete Brain Hub WFP filter");
        }
    }
}

void RemoveSublayer(HANDLE engine, const GUID& sublayer) {
    const DWORD result = FwpmSubLayerDeleteByKey0(engine, &sublayer);
    if (result != static_cast<DWORD>(FWP_E_SUBLAYER_NOT_FOUND)) Check(result, "Delete Brain Hub WFP sublayer");
}

void ChangePolicy(HANDLE engine, bool enable, BYTE firstApp) {
    Transaction transaction(engine);
    RemoveRules(engine, policyLayer, firstApp, appCount);
    if (firstApp == 0) RemoveSublayer(engine, policyLayer);
    if (enable) {
        if (firstApp == 0) AddSublayer(engine, policyLayer, true);
        for (BYTE app = firstApp; app < programs.size(); ++app)
            AddPathRules(engine, policyLayer, programs[app], app, true);
        AddPackageRules(engine, policyLayer, claudePackage, claudePackageApp, proxyPort);
    }
    transaction.Commit();
}

unsigned CountActive(HANDLE engine, BYTE end = appCount, const GUID& sublayer = policyLayer, BYTE first = 0) {
    unsigned active = 0;
    for (BYTE app = first; app < end; ++app) {
        for (BYTE rule = 0; rule < rulesPerProgram; ++rule) {
            const GUID id = RuleId(sublayer, app, rule);
            FWPM_FILTER0* filter = nullptr;
            const DWORD result = FwpmFilterGetByKey0(engine, &id, &filter);
            if (result == static_cast<DWORD>(FWP_E_FILTER_NOT_FOUND)) continue;
            Check(result, "Read Brain Hub WFP filter");
            if (IsEqualGUID(filter->subLayerKey, sublayer) &&
                filter->action.type == FWP_ACTION_BLOCK &&
                (filter->flags & FWPM_FILTER_FLAG_PERSISTENT) != 0 &&
                (filter->flags & FWPM_FILTER_FLAG_DISABLED) == 0) ++active;
            FwpmFreeMemory0(reinterpret_cast<void**>(&filter));
        }
    }
    return active;
}

void AddSecondary(HANDLE engine, const GUID& layer, BYTE first, BYTE end, bool persistent,
                  const std::wstring& packageRoot) {
    Transaction transaction(engine);
    if (CountActive(engine) != 0)
        throw std::runtime_error("Remove the legacy policy before installing the Secondary policy.");
    AddSublayer(engine, layer, persistent, persistent);
    if (persistent && first == firstCodexApp)
        RemoveRules(engine, layer, first, end);
    for (BYTE app = first; app < end && app < secondaryPrograms.size(); ++app) {
        if (app < 2) AddChromeRules(engine, layer, app, persistent);
        else if (app < firstCodexApp || app >= firstCodexAlias)
            AddPathRules(engine, layer, secondaryPrograms[app], app, persistent, secondaryPort);
        else if (!AddExactPathRules(engine, layer, packageRoot + secondaryPrograms[app], app, persistent))
            throw std::runtime_error("The installed Codex package differs from the verified executable layout.");
    }
    if (end == secondaryAppCount)
        AddPackageRules(engine, layer, codexPackage, codexPackageApp, secondaryPort, persistent);
    transaction.Commit();
}

void RemoveSecondary(HANDLE engine, BYTE first = 0) {
    Transaction transaction(engine);
    RemoveRules(engine, secondaryLayer, first, secondaryAppCount);
    if (first == 0 || CountActive(engine, firstCodexApp, secondaryLayer) == 0)
        RemoveSublayer(engine, secondaryLayer);
    transaction.Commit();
}

UINT16 SetChromeLoopbackFilter(HANDLE engine, const GUID& layer, BYTE app, UINT16 port,
                               UINT16 firstAllowedPort, UINT16 secondAllowedPort) {
    constexpr BYTE otherLoopbackPortRule = 2;
    const GUID id = RuleId(layer, app, otherLoopbackPortRule);
    FWPM_FILTER0* current = nullptr;
    Check(FwpmFilterGetByKey0(engine, &id, &current), "Read Chrome loopback filter");
    const auto release = [](FWPM_FILTER0* filter) { FwpmFreeMemory0(reinterpret_cast<void**>(&filter)); };
    const std::unique_ptr<FWPM_FILTER0, decltype(release)> owned(current, release);
    if (!IsEqualGUID(current->subLayerKey, layer) ||
        !IsEqualGUID(current->layerKey, FWPM_LAYER_ALE_AUTH_CONNECT_V4) ||
        current->action.type != FWP_ACTION_BLOCK || current->numFilterConditions != 4 ||
        (current->flags & FWPM_FILTER_FLAG_PERSISTENT) == 0 ||
        (current->flags & FWPM_FILTER_FLAG_DISABLED) != 0)
        throw std::runtime_error("Unexpected Chrome filter; no changes applied.");

    auto* condition = current->filterCondition;
    while (condition != current->filterCondition + current->numFilterConditions &&
           !IsEqualGUID(condition->fieldKey, FWPM_CONDITION_IP_REMOTE_PORT)) ++condition;
    if (condition == current->filterCondition + current->numFilterConditions ||
        condition->matchType != FWP_MATCH_NOT_EQUAL || condition->conditionValue.type != FWP_UINT16 ||
        (condition->conditionValue.uint16 != firstAllowedPort && condition->conditionValue.uint16 != secondAllowedPort))
        throw std::runtime_error("Unexpected Chrome loopback port; no changes applied.");

    if (port != 0 && port != condition->conditionValue.uint16) {
        Check(FwpmFilterDeleteByKey0(engine, &id), "Replace Chrome loopback filter");
        condition->conditionValue.uint16 = port;
        current->filterId = 0;
        current->effectiveWeight = {};
        Check(FwpmFilterAdd0(engine, current, nullptr, nullptr), "Add Chrome loopback filter");
    }
    return condition->conditionValue.uint16;
}

void SetChromePort(HANDLE engine, UINT16 port, std::ostream& log) {
    Transaction transaction(engine);
    const UINT16 active = SetChromeLoopbackFilter(engine, policyLayer, 0, port, proxyPort, secondaryPort);
    transaction.Commit();
    log << "Chrome loopback port: " << active << "\n";
}

void SetSecondaryChromePort(HANDLE engine, UINT16 port, std::ostream& log) {
    Transaction transaction(engine);
    if (CountActive(engine, firstCodexApp, secondaryLayer) != firstCodexApp * rulesPerProgram)
        throw std::runtime_error("Chrome protection is incomplete; no changes applied.");
    const UINT16 active = SetChromeLoopbackFilter(engine, secondaryLayer, 0, port, secondaryPort, tertiaryPort);
    for (BYTE app = 1; app < firstCodexApp; ++app) {
        if (SetChromeLoopbackFilter(engine, secondaryLayer, app, port, secondaryPort, tertiaryPort) != active)
            throw std::runtime_error("Chrome filters use different ports.");
    }
    transaction.Commit();
    log << "Chrome loopback port: " << active << "\n";
}

struct Socket {
    SOCKET handle;
    Socket(int family, int type) : handle(socket(family, type, 0)) {
        if (handle == INVALID_SOCKET) throw ApiError("Create test socket", WSAGetLastError());
    }
    ~Socket() { closesocket(handle); }
    Socket(const Socket&) = delete;
    Socket& operator=(const Socket&) = delete;
};

struct TestEndpoint {
    Socket socket;
    sockaddr_storage address{};
    int length;
    TestEndpoint(int family, int type, UINT32 ip = loopback) : socket(family, type), length(sizeof(address)) {
        if (family == AF_INET) {
            auto& v4 = reinterpret_cast<sockaddr_in&>(address);
            v4.sin_family = AF_INET;
            v4.sin_addr.s_addr = htonl(ip);
        } else {
            auto& v6 = reinterpret_cast<sockaddr_in6&>(address);
            v6.sin6_family = AF_INET6;
            v6.sin6_addr = in6addr_loopback;
        }
        const int size = family == AF_INET ? sizeof(sockaddr_in) : sizeof(sockaddr_in6);
        if (bind(socket.handle, reinterpret_cast<const sockaddr*>(&address), size) != 0 ||
            getsockname(socket.handle, reinterpret_cast<sockaddr*>(&address), &length) != 0 ||
            (type == SOCK_STREAM && listen(socket.handle, SOMAXCONN) != 0))
            throw ApiError("Bind test listener", WSAGetLastError());
    }
    const sockaddr* Address() const { return reinterpret_cast<const sockaddr*>(&address); }
};

int Connect(const sockaddr* address, int length) {
    Socket client(address->sa_family, SOCK_STREAM);
    u_long nonblocking = 1;
    if (ioctlsocket(client.handle, FIONBIO, &nonblocking) != 0) return WSAGetLastError();
    if (connect(client.handle, address, length) == 0) return 0;
    int error = WSAGetLastError();
    if (error != WSAEWOULDBLOCK) return error;
    fd_set ready{}, failed{};
    FD_SET(client.handle, &ready);
    FD_SET(client.handle, &failed);
    timeval timeout{2, 0};
    const int selected = select(0, nullptr, &ready, &failed, &timeout);
    if (selected == 0) return WSAETIMEDOUT;
    if (selected == SOCKET_ERROR) return WSAGetLastError();
    int size = sizeof(error);
    return getsockopt(client.handle, SOL_SOCKET, SO_ERROR, reinterpret_cast<char*>(&error), &size) == 0
        ? error : WSAGetLastError();
}

std::unique_ptr<TestEndpoint> OtherIPv4Listener() {
    ULONG size = 16 * 1024;
    std::vector<BYTE> storage(size);
    constexpr ULONG flags = GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER;
    auto* list = reinterpret_cast<IP_ADAPTER_ADDRESSES*>(storage.data());
    ULONG result = GetAdaptersAddresses(AF_INET, flags, nullptr, list, &size);
    if (result == ERROR_BUFFER_OVERFLOW) {
        storage.resize(size);
        list = reinterpret_cast<IP_ADAPTER_ADDRESSES*>(storage.data());
        result = GetAdaptersAddresses(AF_INET, flags, nullptr, list, &size);
    }
    Check(result, "Read active IPv4 adapters");
    for (auto* adapter = list; adapter != nullptr; adapter = adapter->Next) {
        if (adapter->OperStatus != IfOperStatusUp || adapter->IfType == IF_TYPE_SOFTWARE_LOOPBACK) continue;
        for (auto* entry = adapter->FirstUnicastAddress; entry != nullptr; entry = entry->Next) {
            const auto* address = reinterpret_cast<const sockaddr_in*>(entry->Address.lpSockaddr);
            try {
                auto listener = std::make_unique<TestEndpoint>(AF_INET, SOCK_STREAM, ntohl(address->sin_addr.s_addr));
                if (Connect(listener->Address(), listener->length) == 0) return listener;
            } catch (const ApiError&) {
                // An address can disappear while the active adapter list is being read.
            }
        }
    }
    throw std::runtime_error("No reachable local IPv4 interface for the denial test");
}

bool DeliverUdp(const TestEndpoint& receiver) {
    Socket client(AF_INET, SOCK_DGRAM);
    if (sendto(client.handle, "T", 1, 0, receiver.Address(), receiver.length) == SOCKET_ERROR) {
        const auto error = WSAGetLastError();
        if (error == WSAEACCES) return false;
        throw ApiError("Send local UDP test", error);
    }
    fd_set readable{};
    FD_SET(receiver.socket.handle, &readable);
    timeval timeout{0, 400000};
    const auto selected = select(0, &readable, nullptr, nullptr, &timeout);
    if (selected == SOCKET_ERROR) throw ApiError("Read local UDP test", WSAGetLastError());
    if (selected == 0) return false;
    char marker = 0;
    return recv(receiver.socket.handle, &marker, 1, 0) == 1 && marker == 'T';
}

void Expect(int actual, int expected, const char* test, std::ostream& log) {
    log << test << ": " << actual << " (expected " << expected << ")\n";
    if (actual != expected) throw std::runtime_error(test);
}

void TestPolicy(std::ostream& log, UINT16 port = proxyPort) {
    WSADATA winsock{};
    Check(WSAStartup(MAKEWORD(2, 2), &winsock), "Initialize Winsock");
    struct Cleanup { ~Cleanup() { WSACleanup(); } } cleanup;
    const TestEndpoint tcp4(AF_INET, SOCK_STREAM);
    const TestEndpoint tcp6(AF_INET6, SOCK_STREAM), udp4(AF_INET, SOCK_DGRAM);
    const auto tcpOtherAddress = OtherIPv4Listener();
    sockaddr_in proxy{};
    proxy.sin_family = AF_INET;
    proxy.sin_addr.s_addr = htonl(loopback);
    proxy.sin_port = htons(port);
    const auto* proxyAddress = reinterpret_cast<const sockaddr*>(&proxy);

    Expect(Connect(tcp4.Address(), tcp4.length), 0, "Local IPv4 TCP baseline", log);
    Expect(Connect(tcpOtherAddress->Address(), tcpOtherAddress->length), 0, "Other IPv4 address baseline", log);
    Expect(Connect(tcp6.Address(), tcp6.length), 0, "Local IPv6 TCP baseline", log);
    Expect(DeliverUdp(udp4), true, "Local UDP baseline", log);
    Expect(Connect(proxyAddress, sizeof(proxy)), 0, "Xray TCP baseline", log);

    wchar_t image[MAX_PATH]{};
    const DWORD imageLength = GetModuleFileNameW(nullptr, image, ARRAYSIZE(image));
    if (imageLength == 0 || imageLength >= ARRAYSIZE(image)) throw std::runtime_error("Could not find test executable");
    auto* filename = std::wcsrchr(image, L'\\');
    if (filename == nullptr) throw std::runtime_error("Invalid test executable path");
    CharLowerBuffW(filename, static_cast<DWORD>(std::wcslen(filename)));
    {
        Engine temporary(true);
        Transaction transaction(temporary.handle);
        AddSublayer(temporary.handle, testLayer, false);
        AddPathRules(temporary.handle, testLayer, filename, 0, false, port);
        transaction.Commit();

        Expect(Connect(tcp4.Address(), tcp4.length), WSAEACCES, "Other local TCP port denied", log);
        Expect(Connect(tcpOtherAddress->Address(), tcpOtherAddress->length), WSAEACCES, "Other IPv4 address denied", log);
        Expect(Connect(tcp6.Address(), tcp6.length), WSAEACCES, "IPv6 TCP denied", log);
        Expect(DeliverUdp(udp4), false, "Local UDP denied", log);
        Expect(Connect(proxyAddress, sizeof(proxy)), 0, "Xray TCP allowed", log);
    }
    Expect(Connect(tcp4.Address(), tcp4.length), 0, "Temporary test filter removed", log);
}

bool WaitForConfirmation(const wchar_t* receipt) {
    for (unsigned retry = 0; retry < 120; ++retry) {
        if (GetFileAttributesW(receipt) != INVALID_FILE_ATTRIBUTES) return true;
        Sleep(500);
    }
    return false;
}

int SecondaryCommand(const std::wstring& command, const wchar_t* confirmation, std::ostream& log) {
    if (command == L"secondary-test") {
        TestPolicy(log, secondaryPort);
        return 0;
    }
    Engine engine;
    if (command == L"secondary-chrome-tertiary" || command == L"secondary-chrome-secondary" ||
        command == L"secondary-chrome-port") {
        const UINT16 port = command == L"secondary-chrome-tertiary" ? tertiaryPort :
                            command == L"secondary-chrome-secondary" ? secondaryPort : 0;
        SetSecondaryChromePort(engine.handle, port, log);
        return 0;
    }
    if (command == L"secondary-status") {
        log << "Chrome filters: " << CountActive(engine.handle, firstCodexApp, secondaryLayer)
            << "/" << firstCodexApp * rulesPerProgram << "\n"
            << "Codex filters: " << CountActive(engine.handle, secondaryAppCount, secondaryLayer, firstCodexApp)
            << "/" << (secondaryAppCount - firstCodexApp) * rulesPerProgram << "\n";
        return 0;
    }
    if (command == L"secondary-remove" || command == L"secondary-codex-remove") {
        RemoveSecondary(engine.handle, command == L"secondary-remove" ? 0 : firstCodexApp);
        return 0;
    }
    const bool chrome = command == L"secondary-chrome-apply";
    if (!confirmation || (!chrome && command != L"secondary-codex-apply")) return 2;
    const BYTE first = chrome ? 0 : firstCodexApp;
    const BYTE end = chrome ? firstCodexApp : secondaryAppCount;
    const unsigned before = CountActive(engine.handle, end, secondaryLayer, first);
    if (chrome && before == static_cast<unsigned>(end - first) * rulesPerProgram) {
        log << "Protection already installed\n";
        return 0;
    }
    if ((chrome && before != 0) || GetFileAttributesW(confirmation) != INVALID_FILE_ATTRIBUTES)
        throw std::runtime_error("Unexpected filters or stale confirmation file.");
    const std::wstring packageRoot = chrome ? L"" : CodexPackageRoot();
    TestPolicy(log, secondaryPort);
    Engine provisional(true);
    AddSecondary(provisional.handle, secondaryTestLayer, first, end, false, packageRoot);
    log << "Ready for post-install validation\n" << std::flush;
    if (WaitForConfirmation(confirmation)) {
        if (!chrome && CodexPackageRoot() != packageRoot)
            throw std::runtime_error("The Codex package changed during validation. Run the check again.");
        AddSecondary(engine.handle, secondaryLayer, first, end, true, packageRoot);
        log << "Post-install validation confirmed\n";
        return 0;
    }
    log << "No confirmation. Temporary filters removed at session close.\n";
    return 1;
}
}

int wmain(int argc, wchar_t** argv) {
    if (argc < 2 || argc > 4) {
        std::cerr << "Usage: ProxyGuard.exe <action> [log-file] [apply-confirmation-file]\n";
        return 2;
    }
    std::ofstream file;
    if (argc >= 3) {
        file.open(argv[2], std::ios::out | std::ios::trunc);
        if (!file) return 2;
    }
    std::ostream& log = file.is_open() ? static_cast<std::ostream&>(file) : std::cout;
    try {
        const std::wstring command = argv[1];
        if (command.rfind(L"secondary-", 0) == 0)
            return SecondaryCommand(command, argc == 4 ? argv[3] : nullptr, log);
        if (argc == 4 && command != L"apply") return 2;
        if (command == L"chrome-secondary" || command == L"chrome-primary" || command == L"chrome-port") {
            Engine engine;
            const unsigned expected = appCount * rulesPerProgram;
            if (CountActive(engine.handle) != expected)
                throw std::runtime_error("Incomplete Brain Hub protection; no changes applied.");
            const UINT16 port = command == L"chrome-secondary" ? 18081 : command == L"chrome-primary" ? proxyPort : 0;
            SetChromePort(engine.handle, port, log);
            log << "Persistent block filters: " << CountActive(engine.handle) << "/" << expected << "\n";
            return 0;
        }
        if (command == L"test" || command == L"apply") TestPolicy(log);
        if (command == L"apply" || command == L"remove" || command == L"remove-additional" ||
            command == L"remove-claude-hardening" || command == L"status") {
            Engine engine;
            const unsigned before = CountActive(engine.handle);
            const unsigned existing = CountActive(engine.handle, firstAdditionalApp);
            const unsigned legacy = CountActive(engine.handle, firstClaudeHardeningApp);
            const unsigned expected = appCount * rulesPerProgram;
            BYTE firstApp = 0;
            if (legacy == firstClaudeHardeningApp * rulesPerProgram) firstApp = firstClaudeHardeningApp;
            else if (existing == firstAdditionalApp * rulesPerProgram) firstApp = firstAdditionalApp;
            if (command == L"remove") ChangePolicy(engine.handle, false, 0);
            if (command == L"remove-additional") ChangePolicy(engine.handle, false, firstAdditionalApp);
            if (command == L"remove-claude-hardening") ChangePolicy(engine.handle, false, firstClaudeHardeningApp);
            if (command == L"apply" && before != expected) {
                if (CountActive(engine.handle, secondaryAppCount, secondaryLayer) != 0)
                    throw std::runtime_error("Secondary protection is already installed.");
                if (before != static_cast<unsigned>(firstApp) * rulesPerProgram)
                    throw std::runtime_error("Unexpected existing rules. Stop before replacing existing protection.");
                ChangePolicy(engine.handle, true, firstApp);
            }
            const unsigned active = CountActive(engine.handle);
            log << "Persistent block filters: " << active << "/" << expected << "\n";
            if (command == L"apply" && active != expected) return 1;
            if (command == L"remove" && active != 0) return 1;
            if (command == L"remove-additional" && active != existing) return 1;
            if (command == L"remove-claude-hardening" && active != legacy) return 1;
            if (argc == 4) {
                log << "Ready for post-install validation\n" << std::flush;
                if (WaitForConfirmation(argv[3])) {
                    log << "Post-install validation confirmed\n";
                    return 0;
                }
                if (before != expected) ChangePolicy(engine.handle, false, firstApp);
                log << "No confirmation. Newly added rules rolled back.\n";
                return 1;
            }
        } else if (command != L"test") {
            log << "Unknown action\n";
            return 2;
        }
        return 0;
    } catch (const ApiError& error) {
        log << error.what() << ": 0x" << std::hex << error.code << "\n";
    } catch (const std::exception& error) {
        log << error.what() << "\n";
    }
    return 1;
}
