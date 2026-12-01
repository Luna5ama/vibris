#pragma once

#include <atomic>
#include <filesystem>
#include <memory>
#include <string>

#include <grpcpp/channel.h>

#include "tool_registry.hpp"

namespace vibris::mcp {

using RuntimeWorkLease = std::shared_ptr<void>;

class RuntimeStart final {
public:
    RuntimeStart(std::string address, std::filesystem::path deployment);
    [[nodiscard]] ToolOutcome ensure_online(const Json& arguments) const;
    [[nodiscard]] ToolOutcome prepare_work(RuntimeWorkLease& lease, bool needs_runtime = true) const;
    static int supervise_private_runtime(const std::filesystem::path& deployment);
    [[nodiscard]] std::shared_ptr<grpc::Channel> channel() const { return channel_; }
    void interrupt() noexcept { interrupted_.store(true); }

private:
    std::string address_;
    std::filesystem::path deployment_;
    std::shared_ptr<grpc::Channel> channel_;
    std::atomic_bool interrupted_ = false;
};

} // namespace vibris::mcp
