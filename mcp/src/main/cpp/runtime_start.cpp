#include "runtime_start.hpp"

#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <iphlpapi.h>
#include <objbase.h>
#include <shellapi.h>
#include <tlhelp32.h>
#include <wbemidl.h>
#include <wrl/client.h>

#include <algorithm>
#include <array>
#include <charconv>
#include <chrono>
#include <cwchar>
#include <fstream>
#include <memory>
#include <optional>
#include <stdexcept>
#include <thread>
#include <vector>

#include "protocol_version.hpp"
#include "result_mapper.hpp"
#include "git_process.hpp"
#include "vibris_control.grpc.pb.h"

#include <grpcpp/grpcpp.h>

namespace vibris::mcp {
namespace {

using namespace std::chrono_literals;
using Microsoft::WRL::ComPtr;
namespace fs = std::filesystem;
namespace control = ::vibris::control::v2;

constexpr std::wstring_view game_marker = L"-Dvibris.launch.gameDirectory=";
constexpr std::chrono::seconds pending_timeout{240};
constexpr std::size_t max_batch_history = 128;

struct BatchIdentity {
    DWORD pid;
    std::uint64_t created;
    bool operator==(const BatchIdentity&) const = default;
};

std::vector<BatchIdentity> batch_identities(const Json& entries) {
    if (!entries.is_array() || entries.size() > max_batch_history) {
        throw std::invalid_argument("Invalid verified restart process list.");
    }
    std::vector<BatchIdentity> result;
    for (const auto& entry : entries) {
        if (!entry.is_array() || entry.size() != 2 || !entry[0].is_number_unsigned() ||
            !entry[1].is_number_unsigned() || entry[0] == 0 || entry[0] > UINT32_MAX || entry[1] == 0) {
            throw std::invalid_argument("Invalid verified restart process identity.");
        }
        result.push_back({entry[0].get<DWORD>(), entry[1].get<std::uint64_t>()});
    }
    return result;
}

struct Deployment {
    fs::path game;
    fs::path launcher;
    fs::path observed_launcher;
    fs::path legacy_restart;
    std::vector<std::wstring> launcher_arguments;
    bool use_configured_restart_entry = false;
    bool private_desktop = false;
    std::vector<BatchIdentity> verified_legacy_batches;
    std::uint64_t resolved_legacy_receipt = 0;
};

fs::path utf8_path(std::string_view value) {
    return fs::path(std::u8string(value.begin(), value.end()));
}

std::string path_utf8(const fs::path& path) {
    const auto bytes = path.u8string();
    return {bytes.begin(), bytes.end()};
}

fs::path path_field(const Json& json, const char* key) {
    const auto value = json.at(key).get<std::string>();
    if (value.find('\0') != std::string::npos) throw std::invalid_argument("Invalid deployment path.");
    auto path = utf8_path(value);
    if (!path.is_absolute() || path.root_name().native().size() != 2) {
        throw std::invalid_argument("Expected an absolute local drive path.");
    }
    return path;
}

bool same_file(const fs::path& left, const fs::path& right) {
    std::error_code error;
    return fs::equivalent(left, right, error) && !error;
}

fs::path configured_restart_batch(const Deployment& deployment) {
    const auto config_path = deployment.game / "config" / "vibris" / "server.json";
    if (deployment.legacy_restart.empty() || !fs::is_regular_file(config_path) ||
        fs::file_size(config_path) > 128 * 1024) {
        throw std::invalid_argument("The deployed restart entry must match the dedicated game's server.json.");
    }
    std::ifstream config(config_path, std::ios::binary);
    const auto restart = path_field(Json::parse(config), "restart_executable");
    if (!same_file(restart, deployment.legacy_restart) ||
        !fs::is_regular_file(fs::symlink_status(deployment.legacy_restart))) {
        throw std::invalid_argument("The deployed restart entry must be the configured ordinary file.");
    }
    const auto batch = fs::canonical(deployment.legacy_restart);
    const auto extension = batch.extension().native();
    if ((_wcsicmp(extension.c_str(), L".bat") != 0 && _wcsicmp(extension.c_str(), L".cmd") != 0) ||
        batch.native().find_first_of(L"\"%!&|<>^()\r\n") != std::wstring::npos) {
        throw std::invalid_argument("Expected a batch path without command interpreter metacharacters.");
    }
    return batch;
}

Deployment load_deployment(const fs::path& path) {
    if (!fs::is_regular_file(path) || fs::file_size(path) > 8192) {
        throw std::invalid_argument("Missing or oversized startup configuration.");
    }
    std::ifstream input(path, std::ios::binary);
    const auto json = Json::parse(input);
    if (!json.is_object()) throw std::invalid_argument("Expected a deployment object.");
    for (const auto& field : json.items()) {
        const auto& key = field.key();
        if (key != "game_directory" && key != "launcher_executable" && key != "launcher_arguments" &&
            key != "observed_launcher" && key != "legacy_restart_entry" &&
            key != "use_configured_restart_entry" && key != "verified_legacy_startup" && key != "private_desktop") {
            throw std::invalid_argument("Unexpected startup configuration field.");
        }
    }
    Deployment deployment{};
    deployment.game = fs::canonical(path_field(json, "game_directory"));
    if (json.contains("launcher_executable")) {
        deployment.launcher = fs::canonical(path_field(json, "launcher_executable"));
        if (_wcsicmp(deployment.launcher.extension().c_str(), L".exe") != 0 ||
            !fs::is_regular_file(deployment.launcher)) {
            throw std::invalid_argument("Expected a native launcher executable.");
        }
    }
    if (json.contains("launcher_arguments")) {
        const auto& arguments = json.at("launcher_arguments");
        if (deployment.launcher.empty() || !arguments.is_array() || arguments.size() > 16) {
            throw std::invalid_argument("Invalid deployment launcher arguments.");
        }
        for (const auto& argument : arguments) {
            const auto value = argument.get<std::string>();
            if (value.find('\0') != std::string::npos) throw std::invalid_argument("Invalid launcher argument.");
            deployment.launcher_arguments.push_back(utf8_path(value).native());
        }
    }
    if (json.contains("observed_launcher")) {
        deployment.observed_launcher = path_field(json, "observed_launcher").lexically_normal();
    }
    if (json.contains("legacy_restart_entry")) {
        deployment.legacy_restart = path_field(json, "legacy_restart_entry").lexically_normal();
    }
    deployment.use_configured_restart_entry = json.value("use_configured_restart_entry", false);
    deployment.private_desktop = json.value("private_desktop", false);
    if (deployment.use_configured_restart_entry) {
        if (!deployment.launcher.empty() || json.contains("launcher_arguments")) {
            throw std::invalid_argument("Choose either the configured restart entry or a native launcher.");
        }
        deployment.launcher = configured_restart_batch(deployment);
        deployment.legacy_restart = deployment.launcher;
    }
    if (json.contains("verified_legacy_startup")) {
        const auto& legacy = json.at("verified_legacy_startup");
        if (!deployment.use_configured_restart_entry || !legacy.is_object() || legacy.size() != 2 ||
            !legacy.at("resolved_receipt").is_number_unsigned()) {
            throw std::invalid_argument("Invalid legacy startup reconciliation.");
        }
        deployment.verified_legacy_batches = batch_identities(legacy.at("completed_batches"));
        deployment.resolved_legacy_receipt = legacy.at("resolved_receipt").get<std::uint64_t>();
        if (deployment.verified_legacy_batches.empty() || !deployment.resolved_legacy_receipt) {
            throw std::invalid_argument("Legacy startup reconciliation requires verified processes and a receipt.");
        }
    }
    if (!fs::is_directory(deployment.game / "config" / "vibris")) {
        throw std::invalid_argument("The dedicated game directory is missing config/vibris.");
    }
    if (deployment.private_desktop && deployment.launcher.empty()) {
        throw std::invalid_argument("Private desktop needs a trusted launcher entry.");
    }
    return deployment;
}

class Handle {
public:
    explicit Handle(HANDLE value) noexcept : value_(value) {}
    ~Handle() { if (value_ != INVALID_HANDLE_VALUE && value_ != nullptr) CloseHandle(value_); }
    Handle(const Handle&) = delete;
    Handle& operator=(const Handle&) = delete;
    [[nodiscard]] HANDLE get() const { return value_; }
private:
    HANDLE value_;
};

class ActivityLease final {
public:
    explicit ActivityLease(const fs::path& game)
        : file_(CreateFileW((game / "config/vibris/mcp-activity.lock").c_str(),
              GENERIC_READ | GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr, OPEN_ALWAYS,
              FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT, nullptr)) {
        BY_HANDLE_FILE_INFORMATION info{};
        if (file_.get() == INVALID_HANDLE_VALUE || GetFileType(file_.get()) != FILE_TYPE_DISK ||
            !GetFileInformationByHandle(file_.get(), &info) ||
            info.dwFileAttributes & (FILE_ATTRIBUTE_REPARSE_POINT | FILE_ATTRIBUTE_DIRECTORY)) {
            throw std::runtime_error("The MCP activity file must be an ordinary file.");
        }
    }

    bool try_lock() {
        if (LockFileEx(file_.get(), LOCKFILE_FAIL_IMMEDIATELY, 0, 1, 0, &range_)) {
            locked_ = true;
            touch();
            return true;
        }
        if (GetLastError() == ERROR_LOCK_VIOLATION) return false;
        throw std::runtime_error("Cannot reserve the dedicated game's activity gate.");
    }

    ~ActivityLease() {
        if (!locked_) return;
        touch();
        UnlockFileEx(file_.get(), 0, 1, 0, &range_);
    }

private:
    void touch() const noexcept {
        FILETIME now{};
        GetSystemTimePreciseAsFileTime(&now);
        SetFileTime(file_.get(), nullptr, nullptr, &now);
    }
    Handle file_;
    OVERLAPPED range_{};
    bool locked_ = false;
};

std::optional<std::uint64_t> process_creation_time(HANDLE process) {
    FILETIME created{}, exit{}, kernel{}, user{};
    if (!process || !GetProcessTimes(process, &created, &exit, &kernel, &user)) return std::nullopt;
    return (static_cast<std::uint64_t>(created.dwHighDateTime) << 32) | created.dwLowDateTime;
}

std::optional<BatchIdentity> batch_identity(DWORD pid) {
    const Handle process(OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION | SYNCHRONIZE, FALSE, pid));
    const auto created = process_creation_time(process.get());
    if (!created || WaitForSingleObject(process.get(), 0) != WAIT_TIMEOUT) return std::nullopt;
    return BatchIdentity{pid, *created};
}

bool process_may_be_running(DWORD pid) {
    const Handle process(OpenProcess(SYNCHRONIZE, FALSE, pid));
    if (!process.get()) return GetLastError() != ERROR_INVALID_PARAMETER;
    return WaitForSingleObject(process.get(), 0) != WAIT_OBJECT_0;
}

// The existing launch guard serializes reads and writes of this companion file.
class BatchHistory final {
public:
    explicit BatchHistory(const Deployment& deployment)
        : path_(deployment.game / "config" / "vibris" / "mcp-start.completed.json"),
          batch_(path_utf8(deployment.legacy_restart)), legacy_(deployment.verified_legacy_batches) {
        if (!fs::exists(path_)) return;
        if (!fs::is_regular_file(fs::symlink_status(path_)) || fs::file_size(path_) > 16384) {
            throw std::runtime_error("Invalid verified restart history.");
        }
        std::ifstream input(path_, std::ios::binary);
        const auto json = Json::parse(input);
        if (json.at("batch") == batch_) completed_ = batch_identities(json.at("processes"));
    }

    [[nodiscard]] bool completed(const BatchIdentity& identity) const {
        return std::ranges::find(completed_, identity) != completed_.end() ||
            std::ranges::find(legacy_, identity) != legacy_.end();
    }

    void confirm(const BatchIdentity& identity) {
        if (completed(identity)) return;
        std::erase_if(completed_, [](const auto& old) { return batch_identity(old.pid) != old; });
        if (completed_.size() >= max_batch_history) throw std::runtime_error("Too many completed restart processes.");
        completed_.push_back(identity);
        auto entries = Json::array();
        for (const auto& entry : completed_) entries.push_back(Json::array({entry.pid, entry.created}));
        auto temp = path_;
        temp += L".tmp";
        std::ofstream output(temp, std::ios::binary | std::ios::trunc);
        output << Json{{"batch", batch_}, {"processes", std::move(entries)}};
        output.close();
        if (!output || !MoveFileExW(temp.c_str(), path_.c_str(), MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) {
            throw std::runtime_error("Cannot persist verified restart history.");
        }
    }

private:
    fs::path path_;
    std::string batch_;
    const std::vector<BatchIdentity>& legacy_;
    std::vector<BatchIdentity> completed_;
};

class LaunchGuard final {
public:
    explicit LaunchGuard(const fs::path& directory)
        : file_(CreateFileW((directory / "config" / "vibris" / "mcp-start.guard").c_str(),
              GENERIC_READ | GENERIC_WRITE, 0, nullptr, OPEN_ALWAYS,
              FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT, nullptr)) {
        if (file_.get() == INVALID_HANDLE_VALUE) {
            if (GetLastError() == ERROR_SHARING_VIOLATION) return;
            throw std::runtime_error("Cannot lock the deployment's startup guard.");
        }
        BY_HANDLE_FILE_INFORMATION info{};
        if (!GetFileInformationByHandle(file_.get(), &info) ||
            (info.dwFileAttributes & (FILE_ATTRIBUTE_REPARSE_POINT | FILE_ATTRIBUTE_DIRECTORY))) {
            throw std::runtime_error("The startup guard must be an ordinary file.");
        }
    }

    [[nodiscard]] bool locked() const { return file_.get() != INVALID_HANDLE_VALUE; }

    // A nonzero receipt survives EOF, launch timeout, and an MCP crash during admission.
    [[nodiscard]] std::uint64_t receipt() const {
        LARGE_INTEGER size{};
        if (!GetFileSizeEx(file_.get(), &size)) throw std::runtime_error("Cannot read the startup guard.");
        if (size.QuadPart == 0) return 0;
        std::uint64_t value = 0;
        DWORD count = 0;
        if (size.QuadPart != sizeof(value) || !SetFilePointerEx(file_.get(), {}, nullptr, FILE_BEGIN) ||
            !ReadFile(file_.get(), &value, sizeof(value), &count, nullptr) || count != sizeof(value)) {
            throw std::runtime_error("The startup guard is unreadable.");
        }
        return value;
    }

    void set_receipt(std::uint64_t value) const {
        DWORD count = 0;
        if (!SetFilePointerEx(file_.get(), {}, nullptr, FILE_BEGIN) ||
            !WriteFile(file_.get(), &value, sizeof(value), &count, nullptr) || count != sizeof(value) ||
            !FlushFileBuffers(file_.get())) {
            throw std::runtime_error("Cannot persist the startup guard.");
        }
    }

private:
    Handle file_;
};

std::uint64_t unix_seconds() {
    return static_cast<std::uint64_t>(std::chrono::duration_cast<std::chrono::seconds>(
        std::chrono::system_clock::now().time_since_epoch()).count());
}

std::optional<unsigned> loopback_port(std::string_view address) {
    constexpr std::string_view prefix = "127.0.0.1:";
    if (!address.starts_with(prefix)) return std::nullopt;
    address.remove_prefix(prefix.size());
    unsigned port = 0;
    const auto parsed = std::from_chars(address.data(), address.data() + address.size(), port);
    return parsed.ec == std::errc{} && parsed.ptr == address.data() + address.size() && port > 0 && port < 65536
        ? std::optional{port} : std::nullopt;
}

std::vector<std::byte> tcp_listeners(ULONG address_family) {
    DWORD bytes = 0;
    GetExtendedTcpTable(nullptr, &bytes, FALSE, address_family, TCP_TABLE_OWNER_PID_LISTENER, 0);
    std::vector<std::byte> rows(bytes);
    DWORD result = ERROR_INSUFFICIENT_BUFFER;
    for (int attempt = 0; attempt < 3 && result == ERROR_INSUFFICIENT_BUFFER; ++attempt) {
        rows.resize(bytes);
        result = GetExtendedTcpTable(rows.data(), &bytes, FALSE, address_family, TCP_TABLE_OWNER_PID_LISTENER, 0);
    }
    if (result != NO_ERROR) throw std::runtime_error("Cannot inspect the loopback listener.");
    return rows;
}

unsigned host_port(DWORD port) {
    return ((port & 0xff) << 8) | ((port >> 8) & 0xff);
}

std::optional<DWORD> listener(unsigned port) {
    std::optional<DWORD> owner;
    const auto observe = [&owner](DWORD pid) {
        if (owner && owner != pid) throw std::runtime_error("The loopback listener is ambiguous.");
        owner = pid;
    };
    const auto ipv4 = tcp_listeners(AF_INET);
    const auto& table = *reinterpret_cast<const MIB_TCPTABLE_OWNER_PID*>(ipv4.data());
    for (DWORD i = 0; i < table.dwNumEntries; ++i) {
        const auto& row = table.table[i];
        if (host_port(row.dwLocalPort) == port && (row.dwLocalAddr == 0 || row.dwLocalAddr == 0x0100007f)) {
            observe(row.dwOwningPid);
        }
    }
    const auto ipv6 = tcp_listeners(AF_INET6);
    const auto& table6 = *reinterpret_cast<const MIB_TCP6TABLE_OWNER_PID*>(ipv6.data());
    constexpr unsigned char mapped_loopback[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 255, 255, 127, 0, 0, 1};
    for (DWORD i = 0; i < table6.dwNumEntries; ++i) {
        const auto& row = table6.table[i];
        // The JVM may use an IPv6 socket for an IPv4-mapped bind or a dual-stack wildcard.
        if (host_port(row.dwLocalPort) == port && (std::ranges::equal(row.ucLocalAddr, mapped_loopback) ||
            std::ranges::all_of(row.ucLocalAddr, [](unsigned char value) { return value == 0; }))) {
            observe(row.dwOwningPid);
        }
    }
    return owner;
}

class ComApartment {
public:
    ComApartment() {
        if (FAILED(CoInitializeEx(nullptr, COINIT_MULTITHREADED))) {
            throw std::runtime_error("Cannot initialize Windows process inspection.");
        }
    }
    ~ComApartment() { CoUninitialize(); }
};

class BStr {
public:
    explicit BStr(const wchar_t* value) : value_(SysAllocString(value)) {
        if (!value_) throw std::bad_alloc();
    }
    ~BStr() { SysFreeString(value_); }
    operator BSTR() const { return value_; }
private:
    BSTR value_;
};

std::wstring text_property(IWbemClassObject& object, const wchar_t* name) {
    VARIANT value{};
    if (FAILED(object.Get(name, 0, &value, nullptr, nullptr))) {
        throw std::runtime_error("Windows process inspection could not read a required property.");
    }
    const auto result = value.vt == VT_BSTR && value.bstrVal ? std::wstring(value.bstrVal) : std::wstring{};
    VariantClear(&value);
    return result;
}

DWORD id_property(IWbemClassObject& object, const wchar_t* name) {
    VARIANT value{};
    if (FAILED(object.Get(name, 0, &value, nullptr, nullptr)) || value.vt != VT_I4) {
        VariantClear(&value);
        throw std::runtime_error("Windows process inspection could not read a process ID.");
    }
    return static_cast<DWORD>(value.lVal);
}

bool equal_ci(std::wstring_view left, std::wstring_view right) {
    return CompareStringOrdinal(left.data(), static_cast<int>(left.size()),
        right.data(), static_cast<int>(right.size()), TRUE) == CSTR_EQUAL;
}

enum class JavaIdentity { target, other, unknown };

JavaIdentity identify_java(const std::wstring& command, const Deployment& deployment) {
    int count = 0;
    auto* args = CommandLineToArgvW(command.c_str(), &count);
    if (!args) throw std::runtime_error("Cannot identify a Java process.");
    const auto release = [](wchar_t** value) { LocalFree(value); };
    const std::unique_ptr<wchar_t*, decltype(release)> argv(args, release);
    bool target = false;
    bool other = false;
    bool unresolved = false;
    bool minecraft_or_argfile = false;
    for (int i = 1; i < count; ++i) {
        const std::wstring_view arg(args[i]);
        std::wstring_view path;
        if (arg == L"--gameDir" && i + 1 < count) path = args[i + 1];
        else if (arg.starts_with(L"--gameDir=")) path = arg.substr(10);
        else if (arg.starts_with(game_marker)) path = arg.substr(game_marker.size());
        if (!path.empty()) {
            const fs::path identity(path);
            std::error_code error;
            if (identity.is_absolute() && same_file(identity, deployment.game)) target = true;
            else if (identity.is_absolute() && fs::is_directory(identity, error)) other = true;
            else unresolved = true;
        }
        minecraft_or_argfile = minecraft_or_argfile || arg.starts_with(L"@") ||
            arg.ends_with(L".KnotClient") || arg == L"net.minecraft.client.main.Main" ||
            arg.ends_with(L"NewLaunch.jar");
    }
    if (unresolved || (target && other) || (minecraft_or_argfile && !target && !other)) {
        return JavaIdentity::unknown;
    }
    return target ? JavaIdentity::target : JavaIdentity::other;
}

struct ProcessObservation {
    std::vector<DWORD> target_java;
    DWORD target_java_parent = 0;
    std::vector<BatchIdentity> restart_batches;
    bool launcher_open = false;
    bool planned_restart = false;
    bool unidentified_restart_batch = false;
    bool ambiguous = false;
};

ProcessObservation inspect_processes(const Deployment& deployment) {
    ComApartment apartment;
    ComPtr<IWbemLocator> locator;
    ComPtr<IWbemServices> services;
    ComPtr<IEnumWbemClassObject> cursor;
    std::wstring query = L"SELECT Name, ProcessId, ParentProcessId, ExecutablePath, CommandLine FROM Win32_Process WHERE "
        L"Name='java.exe' OR Name='javaw.exe' OR Name='powershell.exe' OR Name='pwsh.exe' OR Name='cmd.exe'";
    const auto add_launcher_name = [&query](const fs::path& path) {
        if (path.empty()) return;
        const auto name = path.filename().native();
        query += L" OR Name='";
        for (const auto character : name) {
            if (character == L'\\' || character == L'\'') query += L'\\';
            query += character;
        }
        query += L'\'';
    };
    add_launcher_name(deployment.launcher);
    add_launcher_name(deployment.observed_launcher);
    if (FAILED(CoCreateInstance(CLSID_WbemLocator, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&locator))) ||
        FAILED(locator->ConnectServer(BStr(L"ROOT\\CIMV2"), nullptr, nullptr, nullptr, WBEM_FLAG_CONNECT_USE_MAX_WAIT,
            nullptr, nullptr, &services)) ||
        FAILED(CoSetProxyBlanket(services.Get(), RPC_C_AUTHN_WINNT, RPC_C_AUTHZ_NONE, nullptr,
            RPC_C_AUTHN_LEVEL_CALL, RPC_C_IMP_LEVEL_IMPERSONATE, nullptr, EOAC_NONE)) ||
        FAILED(services->ExecQuery(BStr(L"WQL"), BStr(query.c_str()),
            WBEM_FLAG_FORWARD_ONLY | WBEM_FLAG_RETURN_IMMEDIATELY, nullptr, &cursor))) {
        throw std::runtime_error("Cannot inspect Java and launcher processes.");
    }

    ProcessObservation found;
    const auto deadline = std::chrono::steady_clock::now() + 2s;
    while (std::chrono::steady_clock::now() < deadline) {
        ComPtr<IWbemClassObject> process;
        ULONG count = 0;
        const auto status = cursor->Next(250, 1, &process, &count);
        if (status == WBEM_S_FALSE) return found;
        if (status == WBEM_S_TIMEDOUT) continue;
        if (FAILED(status) || count != 1) break;
        const auto name = text_property(*process.Get(), L"Name");
        const bool java = equal_ci(name, L"java.exe") || equal_ci(name, L"javaw.exe");
        const bool launcher = (!deployment.launcher.empty() &&
                equal_ci(name, deployment.launcher.filename().native())) ||
            (!deployment.observed_launcher.empty() &&
                equal_ci(name, deployment.observed_launcher.filename().native()));
        if (launcher) {
            const auto executable = text_property(*process.Get(), L"ExecutablePath");
            if (executable.empty()) found.ambiguous = true;
            else if (same_file(executable, deployment.launcher) ||
                     same_file(executable, deployment.observed_launcher)) found.launcher_open = true;
            if (!java) continue;
        }
        const auto command = text_property(*process.Get(), L"CommandLine");
        if (command.empty()) {
            // MinecraftRestartLauncher uses Windows PowerShell (powershell.exe). PowerShell 7
            // can only be a configured launcher (checked above) or a separately marked helper.
            if (!equal_ci(name, L"pwsh.exe")) {
                found.ambiguous |= process_may_be_running(id_property(*process.Get(), L"ProcessId"));
            }
        } else if (java) {
            const auto identity = identify_java(command, deployment);
            if (identity == JavaIdentity::target) {
                found.target_java.push_back(id_property(*process.Get(), L"ProcessId"));
                found.target_java_parent = id_property(*process.Get(), L"ParentProcessId");
            } else if (identity == JavaIdentity::unknown) found.ambiguous = true;
        } else if (command.find(L"VIBRIS_RESTART_PARENT_PID") != std::wstring::npos &&
                   command.find(L"VIBRIS_RESTART_EXECUTABLE") != std::wstring::npos) {
            // Older mods spawn this helper before relinquishing the game. Its environment
            // belongs to the helper and is not read by the MCP.
            found.planned_restart = true;
        } else if (equal_ci(name, L"cmd.exe") && !deployment.legacy_restart.empty()) {
            std::wstring normalized = command;
            std::ranges::replace(normalized, L'/', L'\\');
            const auto& restart = deployment.legacy_restart.native();
            for (std::size_t i = 0; i + restart.size() <= normalized.size(); ++i) {
                if (equal_ci(std::wstring_view(normalized).substr(i, restart.size()), restart)) {
                    const auto batch = batch_identity(id_property(*process.Get(), L"ProcessId"));
                    if (batch) found.restart_batches.push_back(*batch);
                    else found.unidentified_restart_batch = true;
                    break;
                }
            }
        }
    }
    throw std::runtime_error("Windows process inspection did not finish.");
}

bool restart_batch_pending(const ProcessObservation& observed, const Deployment& deployment) {
    if (observed.unidentified_restart_batch) return true;
    if (observed.restart_batches.empty()) return false;
    const BatchHistory history(deployment);
    if (std::ranges::any_of(observed.restart_batches,
        [&history](const auto& batch) { return !history.completed(batch); })) return true;

    // A childless interpreter is indistinguishable from one about to start Java. Only a
    // confirmed, still-identical interpreter can be skipped, and only without active work.
    const Handle snapshot(CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0));
    PROCESSENTRY32W entry{};
    entry.dwSize = sizeof(entry);
    if (!Process32FirstW(snapshot.get(), &entry)) throw std::runtime_error("Cannot inspect restart process children.");
    do {
        if (equal_ci(entry.szExeFile, L"conhost.exe")) continue;
        const auto parent = std::ranges::find(observed.restart_batches, entry.th32ParentProcessID,
            &BatchIdentity::pid);
        if (parent == observed.restart_batches.end()) continue;
        // Windows retains the numeric parent PID after a parent exits. An older process
        // cannot be a child of the interpreter that subsequently reused that PID.
        const auto child = batch_identity(entry.th32ProcessID);
        if (!child || child->created >= parent->created) return true;
    } while (Process32NextW(snapshot.get(), &entry));
    if (GetLastError() != ERROR_NO_MORE_FILES) throw std::runtime_error("Cannot enumerate restart process children.");
    return false;
}

bool resolved_legacy_receipt(std::uint64_t receipt, const Deployment& deployment, const ProcessObservation& observed) {
    constexpr std::uint64_t windows_epoch_seconds = 11'644'473'600;
    constexpr std::uint64_t ticks_per_second = 10'000'000;
    const auto now = unix_seconds();
    if (!receipt || receipt != deployment.resolved_legacy_receipt || receipt > now ||
        now - receipt < static_cast<std::uint64_t>(pending_timeout.count()) || observed.launcher_open) return false;
    return std::ranges::any_of(observed.restart_batches, [&](const auto& batch) {
        return batch.created / ticks_per_second > windows_epoch_seconds + receipt &&
            std::ranges::find(deployment.verified_legacy_batches, batch) != deployment.verified_legacy_batches.end();
    });
}

bool launch_profile(const Deployment& deployment, std::wstring* desktop = nullptr, HANDLE job = nullptr) {
    auto application = deployment.launcher;
    std::wstring command;
    DWORD flags = 0;
    if (deployment.use_configured_restart_entry) {
        std::array<wchar_t, MAX_PATH> system_directory{};
        const auto count = GetSystemDirectoryW(system_directory.data(), static_cast<UINT>(system_directory.size()));
        if (count == 0) return false;
        if (count >= system_directory.size()) {
            SetLastError(ERROR_INSUFFICIENT_BUFFER);
            return false;
        }
        application = fs::path(system_directory.data()) / "cmd.exe";
        // Echo/output stay in the launcher. The MCP never opens the batch or passes caller arguments to cmd.
        command = quote_git_argument(application.native()) + L" /d /v:off /s /c \"\"" +
            deployment.launcher.native() + L"\"\"";
        flags = CREATE_NO_WINDOW;
    } else {
        command = quote_git_argument(application.native());
        for (const auto& argument : deployment.launcher_arguments) command += L' ' + quote_git_argument(argument);
    }
    STARTUPINFOW startup{};
    startup.cb = sizeof(startup);
    if (desktop) startup.lpDesktop = desktop->data();
    if (job) flags |= CREATE_SUSPENDED | CREATE_NO_WINDOW;
    PROCESS_INFORMATION child{};
    if (!CreateProcessW(application.c_str(), command.data(), nullptr, nullptr, FALSE, flags,
            nullptr, deployment.launcher.parent_path().c_str(), &startup, &child)) return false;
    const Handle process(child.hProcess);
    const Handle thread(child.hThread);
    if (job && (!AssignProcessToJobObject(job, process.get()) || ResumeThread(thread.get()) == DWORD(-1))) {
        const auto error = GetLastError();
        TerminateProcess(process.get(), error);
        SetLastError(error);
        return false;
    }
    return true;
}

struct PrivateLaunch {
    BatchIdentity helper;
    std::uint64_t receipt;
    std::string instance;
};

fs::path private_launch_path(const Deployment& deployment) {
    return deployment.game / "config/vibris/mcp-private-launch.json";
}

std::optional<PrivateLaunch> last_private_launch(const Deployment& deployment) {
    const auto path = private_launch_path(deployment);
    if (!fs::exists(path)) return std::nullopt;
    if (!fs::is_regular_file(fs::symlink_status(path)) || fs::file_size(path) > 1024) {
        throw std::runtime_error("Invalid private desktop startup receipt.");
    }
    std::ifstream input(path, std::ios::binary);
    const auto json = Json::parse(input);
    const auto nonce = json.at("instance").get<std::string>();
    if (nonce.size() != 36 || nonce.find_first_not_of("0123456789ABCDEFabcdef-") != std::string::npos) {
        throw std::runtime_error("Invalid private desktop instance identity.");
    }
    return PrivateLaunch{batch_identities(Json::array({json.at("helper")})).front(),
        json.at("receipt").get<std::uint64_t>(), nonce};
}

bool start_private_supervisor(const Deployment& deployment, const fs::path& config, std::uint64_t receipt) {
    GUID guid{};
    std::array<wchar_t, 39> guid_string{};
    if (FAILED(CoCreateGuid(&guid)) || StringFromGUID2(guid, guid_string.data(), int(guid_string.size())) != 39) {
        SetLastError(ERROR_CANNOT_MAKE);
        return false;
    }
    const std::wstring instance(guid_string.data() + 1, 36);
    std::wstring self(32'768, L'\0');
    const auto size = GetModuleFileNameW(nullptr, self.data(), static_cast<DWORD>(self.size()));
    if (!size || size >= self.size()) return false;
    self.resize(size);
    const auto command = quote_git_argument(self) + L" --supervise-private-runtime " + quote_git_argument(config.native());
    BOOL running_in_job = FALSE;
    if (!IsProcessInJob(GetCurrentProcess(), nullptr, &running_in_job)) return false;
    JOBOBJECT_BASIC_LIMIT_INFORMATION limits{};
    const bool have_limits = running_in_job &&
        QueryInformationJobObject(nullptr, JobObjectBasicLimitInformation, &limits, sizeof(limits), nullptr);
    // Silent breakaway and ordinary nested jobs both use normal process creation.
    bool explicit_breakaway = have_limits && (limits.LimitFlags & JOB_OBJECT_LIMIT_BREAKAWAY_OK) &&
        !(limits.LimitFlags & JOB_OBJECT_LIMIT_SILENT_BREAKAWAY_OK);
    STARTUPINFOW startup{};
    startup.cb = sizeof(startup);
    PROCESS_INFORMATION child{};
    const auto directory = config.parent_path();
    const auto create = [&] {
        auto writable_command = command;
        const DWORD flags = CREATE_NO_WINDOW | CREATE_SUSPENDED | (explicit_breakaway ? CREATE_BREAKAWAY_FROM_JOB : 0);
        return CreateProcessW(self.c_str(), writable_command.data(), nullptr, nullptr, FALSE, flags,
            nullptr, directory.c_str(), &startup, &child) ? ERROR_SUCCESS : GetLastError();
    };
    DWORD error = create();
    if (explicit_breakaway && error == ERROR_ACCESS_DENIED) {
        // The innermost job's limits need not describe the entire host hierarchy.
        explicit_breakaway = false;
        error = create();
    }
    if (error != ERROR_SUCCESS) {
        SetLastError(error);
        return false;
    }
    const Handle process(child.hProcess);
    const Handle thread(child.hThread);
    try {
        const auto created = process_creation_time(process.get());
        if (!created) throw std::runtime_error("Cannot verify the private desktop supervisor's process identity.");
        const auto path = private_launch_path(deployment);
        auto temp = path;
        temp += L".tmp";
        std::ofstream output(temp, std::ios::binary | std::ios::trunc);
        output << Json{{"helper", Json::array({child.dwProcessId, *created})}, {"receipt", receipt},
            {"instance", path_utf8(fs::path(instance))}, {"host_in_job", running_in_job != FALSE},
            {"host_job_limits", have_limits ? Json(limits.LimitFlags) : Json(nullptr)},
            {"explicit_breakaway", explicit_breakaway}};
        output.close();
        if (!output || !MoveFileExW(temp.c_str(), path.c_str(), MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) {
            throw std::runtime_error("Cannot persist the private desktop startup receipt.");
        }
        if (ResumeThread(thread.get()) == DWORD(-1)) {
            throw std::runtime_error("Cannot resume the private desktop supervisor.");
        }
    } catch (...) {
        TerminateProcess(process.get(), ERROR_PROCESS_ABORTED);
        SetLastError(ERROR_PROCESS_ABORTED);
        return false;
    }
    return true;
}

class PrivateDesktop final {
public:
    explicit PrivateDesktop(std::wstring name) : path_(L"WinSta0\\" + name) {
        std::array<wchar_t, 128> station{};
        if (!GetUserObjectInformationW(GetProcessWindowStation(), UOI_NAME, station.data(), sizeof(station), nullptr) ||
            _wcsicmp(station.data(), L"WinSta0") != 0) {
            throw std::runtime_error("Private Minecraft requires the interactive Windows station.");
        }
        // CreateDesktop associates the calling thread with the new desktop. Use a short-lived thread
        // so the desktop handle can be closed after the last supervised child exits.
        std::thread creator([this, &name] {
            handle_ = CreateDesktopW(name.c_str(), nullptr, nullptr, 0,
                DESKTOP_CREATEWINDOW | DESKTOP_READOBJECTS | DESKTOP_ENUMERATE, nullptr);
        });
        creator.join();
        if (!handle_) throw std::runtime_error("Cannot create the private Vibris desktop.");
    }

    ~PrivateDesktop() { CloseDesktop(handle_); }
    PrivateDesktop(const PrivateDesktop&) = delete;
    PrivateDesktop& operator=(const PrivateDesktop&) = delete;
    std::wstring& path() { return path_; }

private:
    std::wstring path_;
    HDESK handle_ = nullptr;
};

bool watch_private_game(const Deployment& deployment, HANDLE job) {
    const auto deadline = std::chrono::steady_clock::now() + pending_timeout;
    do {
        JOBOBJECT_BASIC_ACCOUNTING_INFORMATION active{};
        if (!QueryInformationJobObject(job, JobObjectBasicAccountingInformation, &active, sizeof(active), nullptr) ||
            !active.ActiveProcesses) return false;
        try {
            const auto observed = inspect_processes(deployment);
            for (const auto pid : observed.target_java) {
                const Handle java(OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION | SYNCHRONIZE, FALSE, pid));
                BOOL owned = FALSE;
                if (java.get() && IsProcessInJob(java.get(), job, &owned) && owned) {
                    return WaitForSingleObject(java.get(), INFINITE) == WAIT_OBJECT_0;
                }
            }
        } catch (const std::runtime_error&) {
            // WMI may be momentarily unavailable during startup. The job remains owned.
        }
        std::this_thread::sleep_for(500ms);
    } while (std::chrono::steady_clock::now() < deadline);
    return false;
}

bool reap_private_children(HANDLE job) {
    if (!TerminateJobObject(job, 0)) return false;
    const auto deadline = std::chrono::steady_clock::now() + 10s;
    do {
        JOBOBJECT_BASIC_ACCOUNTING_INFORMATION active{};
        if (!QueryInformationJobObject(job, JobObjectBasicAccountingInformation, &active, sizeof(active), nullptr)) {
            return false;
        }
        if (!active.ActiveProcesses) return true;
        std::this_thread::sleep_for(50ms);
    } while (std::chrono::steady_clock::now() < deadline);
    return false;
}

ToolFailure pending(std::string phase) {
    return {"STARTUP_PENDING", "The dedicated instance is not ready. Call vibris_ensure_runtime again to wait.",
        true, {{"phase", std::move(phase)}}};
}

} // namespace

int RuntimeStart::supervise_private_runtime(const fs::path& config) {
    try {
        const auto deployment = load_deployment(config);
        const auto record = last_private_launch(deployment);
        if (!deployment.private_desktop || !record || batch_identity(GetCurrentProcessId()) != record->helper) return 1;
        const std::wstring instance(record->instance.begin(), record->instance.end());
        PrivateDesktop desktop(L"Vibris-" + instance);
        if (!SetEnvironmentVariableW(L"VIBRIS_MANAGED_INSTANCE", instance.c_str()) ||
            !SetEnvironmentVariableW(L"VIBRIS_MANAGED_GAME_DIRECTORY", deployment.game.c_str())) return 1;
        const auto restart = deployment.game / "config/vibris" / (L"mcp-restart-" + instance);
        for (;;) {
            {
                const Handle job(CreateJobObjectW(nullptr, nullptr));
                JOBOBJECT_EXTENDED_LIMIT_INFORMATION limits{};
                limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
                if (!job.get() || !SetInformationJobObject(job.get(), JobObjectExtendedLimitInformation,
                        &limits, sizeof(limits)) || !launch_profile(deployment, &desktop.path(), job.get()) ||
                    !watch_private_game(deployment, job.get())) return 1;
                // The verified JVM exited. Keep the supervisor alive until its launcher and helpers exit too.
                if (!reap_private_children(job.get())) return 1;
            }
            if (!fs::remove(restart)) return 0;
        }
    } catch (const std::exception&) {
        return 1;
    }
}

RuntimeStart::RuntimeStart(std::string address, fs::path deployment)
    : address_(std::move(address)), deployment_(std::move(deployment)) {
    if (!deployment_.empty() && loopback_port(address_)) {
        grpc::ChannelArguments args;
        args.SetInt(GRPC_ARG_ENABLE_HTTP_PROXY, 0);
        args.SetInt(GRPC_ARG_MAX_RECONNECT_BACKOFF_MS, 1000);
        channel_ = grpc::CreateCustomChannel(address_, grpc::InsecureChannelCredentials(), args);
    }
}

ToolOutcome RuntimeStart::prepare_work(RuntimeWorkLease& lease, bool needs_runtime) const {
    if (deployment_.empty()) return Json::object(); // Existing online-only deployments remain usable.
    try {
        const auto deployment = load_deployment(deployment_);
        if (deployment.private_desktop) {
            auto activity = std::make_shared<ActivityLease>(deployment.game);
            const auto deadline = std::chrono::steady_clock::now() + 30s;
            while (!activity->try_lock()) {
                if (interrupted_.load() || std::chrono::steady_clock::now() >= deadline) {
                    return ToolFailure{"STARTUP_PENDING", "The managed game is saving and quitting. Retry the same work request.",
                        true, {{"phase", "managed_idle_exit"}}};
                }
                std::this_thread::sleep_for(100ms);
            }
            lease = std::move(activity);
        }
    } catch (const std::exception&) {
        return ToolFailure{"STARTUP_NOT_CONFIGURED", "Check the startup deployment and the dedicated game activity file.", false};
    }
    if (!needs_runtime) return Json::object();
    auto outcome = ensure_online({{"timeout_ms", 180'000}});
    if (auto* failure = std::get_if<ToolFailure>(&outcome); failure && failure->code == "STARTUP_PENDING") {
        failure->message = "The dedicated game is still starting. Retry the same work request; no job was submitted.";
    }
    return outcome;
}

ToolOutcome RuntimeStart::ensure_online(const Json& arguments) const {
    if (deployment_.empty()) {
        return ToolFailure{"STARTUP_NOT_CONFIGURED", "The local MCP deployment needs --startup-config.", false};
    }
    const auto port = loopback_port(address_);
    if (!port) {
        return ToolFailure{"STARTUP_NOT_CONFIGURED", "Startup requires the deployed IPv4 loopback endpoint.", false};
    }

    Deployment deployment;
    try {
        deployment = load_deployment(deployment_);
    } catch (const std::exception&) {
        return ToolFailure{"STARTUP_NOT_CONFIGURED",
            "Check the local startup configuration and the dedicated game directory.", false};
    }

    const auto deadline = std::chrono::steady_clock::now() +
        std::chrono::milliseconds(arguments.value("timeout_ms", 45'000));
    auto stub = control::VibrisControl::NewStub(channel_);
    std::string phase = "checking";
    bool launched_here = false;
    do {
        if (interrupted_.load()) break;
        try {
            const LaunchGuard guard(deployment.game);
            if (!guard.locked()) {
                phase = "checking";
            } else {
                const auto receipt = guard.receipt();
                const auto managed = deployment.private_desktop ? last_private_launch(deployment) : std::nullopt;
                const bool supervisor_active = managed && batch_identity(managed->helper.pid) == managed->helper;
                const auto before = listener(*port);
                // Retain the process identity across inspection and the Core handshake.
                const Handle game(before ? OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION | SYNCHRONIZE,
                    FALSE, *before) : nullptr);
                const auto observed = inspect_processes(deployment);
                const auto owner = listener(*port);
                if (before != owner) {
                    phase = "checking";
                } else if (observed.target_java.size() > 1 ||
                    (owner && std::ranges::find(observed.target_java, *owner) == observed.target_java.end())) {
                    return ToolFailure{"STARTUP_IDENTITY_UNKNOWN",
                        "The loopback listener or the running game does not uniquely identify the configured instance.", false};
                } else if (owner) {
                    if (!game.get()) return ToolFailure{"STARTUP_IDENTITY_UNKNOWN",
                        "Cannot verify the dedicated game's process lifetime.", false};
                    grpc::ClientContext call;
                    call.set_deadline(std::chrono::system_clock::now() + 700ms);
                    control::GetStatusRequest request;
                    request.mutable_protocol_version()->set_major(protocol_major);
                    request.set_detail(control::STATUS_DETAIL_SUMMARY);
                    control::GetStatusResponse response;
                    const auto status = stub->GetStatus(&call, request, &response);
                    phase = "waiting_for_handshake";
                    if (status.ok() && WaitForSingleObject(game.get(), 0) == WAIT_TIMEOUT &&
                        listener(*port) == owner) {
                        if (!protocol_version_supported(response.has_protocol_version(), response.protocol_version()) ||
                            !response.has_status()) {
                            return ToolFailure{"STARTUP_HANDSHAKE_FAILED",
                                "The dedicated game returned an incompatible Core status.", false};
                        }
                        if (response.status().has_restart()) {
                            if (!receipt) guard.set_receipt(unix_seconds());
                            phase = "planned_restart";
                        } else if (response.status().readiness().core_online() &&
                                   response.status().readiness().minecraft_connected()) {
                            const auto game_created = process_creation_time(game.get());
                            const auto parent = std::ranges::find(observed.restart_batches, observed.target_java_parent,
                                &BatchIdentity::pid);
                            if (game_created && parent != observed.restart_batches.end() && parent->created < *game_created &&
                                batch_identity(parent->pid) == *parent) BatchHistory(deployment).confirm(*parent);
                            if (receipt) guard.set_receipt(0);
                            return Json{{"phase", "online"}, {"launched_by_this_call", launched_here},
                                {"process_id", *owner},
                                {"status", ResultMapper::status(response).at("status")}};
                        }
                    } else if (status.error_code() == grpc::StatusCode::FAILED_PRECONDITION ||
                               status.error_code() == grpc::StatusCode::UNIMPLEMENTED) {
                        return ToolFailure{"STARTUP_HANDSHAKE_FAILED",
                            "The dedicated game did not accept the MCP status protocol.", false};
                    }
                } else if (supervisor_active) {
                    phase = "managed_launch_or_exit";
                } else if (observed.planned_restart || restart_batch_pending(observed, deployment)) {
                    if (!receipt) guard.set_receipt(unix_seconds());
                    phase = observed.planned_restart ? "planned_restart" : "waiting_for_launcher";
                } else if (!observed.target_java.empty()) {
                    phase = "waiting_for_handshake";
                } else if (observed.ambiguous) {
                    return ToolFailure{"STARTUP_IDENTITY_UNKNOWN",
                        "A running process could not be ruled out as the dedicated instance or its restart helper.", true};
                } else if (receipt && managed && receipt == managed->receipt) {
                    // The exact private supervisor ended and no matching JVM or launcher remains.
                    guard.set_receipt(0);
                    return ToolFailure{"STARTUP_LAUNCH_FAILED", "The private desktop launcher exited before Core was ready.", true};
                } else if (resolved_legacy_receipt(receipt, deployment, observed)) {
                    // The deployment owner reconciled this exact old receipt against a later verified boot.
                    // Clear it under the same guard as online admission, then repeat live checks before launch.
                    guard.set_receipt(0);
                    phase = "checking";
                } else if (const auto now = unix_seconds(); receipt && now >= receipt &&
                           now - receipt >= static_cast<std::uint64_t>(pending_timeout.count())) {
                    return ToolFailure{"STARTUP_UNCONFIRMED",
                        "A prior launch or restart has no verified outcome. Check the launcher and game before clearing "
                        "the deployment startup guard.", false};
                } else if (observed.launcher_open || receipt) {
                    phase = observed.launcher_open ? "launcher_open" : "launch_requested";
                } else if (deployment.launcher.empty()) {
                    return ToolFailure{"STARTUP_LAUNCH_NOT_CONFIGURED",
                        "The dedicated instance is stopped. Configure a trusted launcher entry for its profile "
                        "or start that profile normally and call this tool to verify the connection.", false};
                } else {
                    if (interrupted_.load()) break;
                    const auto submitted = unix_seconds();
                    guard.set_receipt(submitted);
                    const auto spawned = deployment.private_desktop
                        ? start_private_supervisor(deployment, deployment_, submitted) : launch_profile(deployment);
                    if (!spawned) {
                        const auto launch_error = GetLastError();
                        guard.set_receipt(0);
                        return ToolFailure{"STARTUP_LAUNCH_FAILED", "Windows could not open the deployed launcher.", true,
                            {{"win32_error", launch_error}}};
                    }
                    launched_here = true;
                    phase = "launch_requested";
                }
            }
        } catch (const std::exception& error) {
            return ToolFailure{"STARTUP_INSPECTION_FAILED", error.what(), true};
        }
        const auto remaining = deadline - std::chrono::steady_clock::now();
        if (remaining <= 0ms || interrupted_.load()) break;
        std::this_thread::sleep_for(std::min(remaining, std::chrono::steady_clock::duration(500ms)));
    } while (std::chrono::steady_clock::now() < deadline);

    if (interrupted_.load()) return ToolFailure{"STARTUP_WAIT_INTERRUPTED", "The MCP connection is closing.", true};
    return pending(std::move(phase));
}

} // namespace vibris::mcp
