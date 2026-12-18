// zh_lane - ZH Code egress lane.
//
// A small HTTP CONNECT proxy that runs inside Termux so its sockets enter the
// VPN tunnel owned by the ZH Code Android app. The engine (opencode serve) is
// pointed at this proxy through HTTPS_PROXY; provider traffic therefore leaves
// from the tunnel address instead of the carrier address.
//
// Protocol (same shape as the lane it replaces):
//   GET  /__zh/status        -> JSON status document
//   CONNECT host:port        -> 200 Connection Established, then raw relay
//   anything else            -> 405
//
// Control files (read per request, so the app can change them live):
//   $HOME/.zh/egress_mode.json  {"mode":"warp"}         (informational)
//   $HOME/.zh/strict_proxy.flag existence = fail closed when the target
//                               cannot be resolved/reached
//
// Build:  make            (needs a C++17 compiler; bionic on Termux works)
// Run:    ./zh_lane [port]      default port 41989

#include <arpa/inet.h>
#include <cerrno>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <fstream>
#include <iostream>
#include <map>
#include <memory>
#include <mutex>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <ifaddrs.h>
#include <poll.h>
#include <sstream>
#include <string>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <thread>
#include <unistd.h>
#include <atomic>
#include <chrono>
#include <algorithm>
#include <cctype>
#include <ctime>

namespace {

constexpr int kDefaultPort = 41989;
constexpr size_t kBufSize = 65536;
constexpr int kConnectTimeoutMs = 10000;
constexpr size_t kMaxHeader = 16384;
constexpr unsigned kMaxClients = 64;
constexpr int kHeaderTimeoutMs = 5000;

std::atomic<uint64_t> g_connections{0};
std::atomic<unsigned> g_active{0};
std::atomic<uint64_t> g_bytes_up{0};
std::atomic<uint64_t> g_bytes_down{0};
std::atomic<uint64_t> g_errors{0};
std::chrono::steady_clock::time_point g_started;
std::string g_home;

constexpr size_t kMaxHostCounters = 32;

struct HostCounter {
    std::atomic<uint64_t> connections{0};
    std::atomic<uint64_t> errors{0};
    std::atomic<uint64_t> bytes_up{0};
    std::atomic<uint64_t> bytes_down{0};
};

std::mutex g_host_mutex;
std::map<std::string, std::shared_ptr<HostCounter>> g_hosts;
std::shared_ptr<HostCounter> g_host_other = std::make_shared<HostCounter>();
bool g_host_other_used = false;

std::shared_ptr<HostCounter> host_counter(const std::string& host) {
    std::lock_guard<std::mutex> lock(g_host_mutex);
    auto found = g_hosts.find(host);
    if (found != g_hosts.end()) return found->second;
    if (g_hosts.size() >= kMaxHostCounters) {
        g_host_other_used = true;
        return g_host_other;
    }
    auto counter = std::make_shared<HostCounter>();
    g_hosts.emplace(host, counter);
    return counter;
}

std::string home_dir() {
    const char* h = std::getenv("ZH_HOME");
    if (!h || !*h) h = std::getenv("HOME");
    return h && *h ? std::string(h) : std::string("/data/data/com.termux/files/home");
}

bool file_exists(const std::string& path) {
    struct stat st {};
    return ::stat(path.c_str(), &st) == 0;
}

std::string read_small(const std::string& path, size_t max_len = 512) {
    std::ifstream in(path);
    if (!in) return "";
    std::string out(max_len, '\0');
    in.read(&out[0], static_cast<std::streamsize>(max_len));
    out.resize(static_cast<size_t>(in.gcount()));
    return out;
}

// Extremely small "extract a string value for key from JSON" helper. The lane
// only reads its own control files, so this is enough and keeps the binary
// dependency-free.
std::string json_string_value(const std::string& json, const std::string& key) {
    std::string needle = "\"" + key + "\"";
    size_t pos = json.find(needle);
    if (pos == std::string::npos) return "";
    pos = json.find(':', pos + needle.size());
    if (pos == std::string::npos) return "";
    pos = json.find('"', pos + 1);
    if (pos == std::string::npos) return "";
    size_t end = json.find('"', pos + 1);
    if (end == std::string::npos) return "";
    return json.substr(pos + 1, end - pos - 1);
}

// Parse a non-negative integer field from the small route proof document.
long long json_integer_value(const std::string& json, const std::string& key) {
    std::string needle = "\"" + key + "\"";
    size_t pos = json.find(needle);
    if (pos == std::string::npos) return 0;
    pos = json.find(':', pos + needle.size());
    if (pos == std::string::npos) return 0;
    ++pos;
    while (pos < json.size() && (json[pos] == ' ' || json[pos] == '\t' ||
                                 json[pos] == '\r' || json[pos] == '\n')) ++pos;
    if (pos >= json.size() || !std::isdigit(static_cast<unsigned char>(json[pos]))) return 0;
    long long value = 0;
    size_t digits = 0;
    while (pos < json.size() && std::isdigit(static_cast<unsigned char>(json[pos])) && digits < 15) {
        value = value * 10 + (json[pos] - '0');
        ++pos;
        ++digits;
    }
    return value;
}

bool looks_like_ipv6(const std::string& text) {
    if (text.size() < 2 || text.size() > 45 || text.find(':') == std::string::npos) return false;
    if (!std::all_of(text.begin(), text.end(), [](unsigned char c) {
        return std::isxdigit(c) || c == ':';
    })) return false;
    struct in6_addr parsed {};
    return ::inet_pton(AF_INET6, text.c_str(), &parsed) == 1;
}

struct Config {
    std::string mode = "direct";
    bool strict = false;
    bool paused = false;
};

Config load_config() {
    Config cfg;
    std::string raw = read_small(g_home + "/.zh/egress_mode.json", 4096);
    std::string mode = json_string_value(raw, "mode");
    if (!mode.empty()) cfg.mode = mode;
    cfg.strict = file_exists(g_home + "/.zh/strict_proxy.flag");
    cfg.paused = file_exists(g_home + "/.zh/paused.flag");
    return cfg;
}

std::string json_escape(const std::string& in) {
    std::string out;
    out.reserve(in.size() + 8);
    for (char c : in) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (static_cast<unsigned char>(c) < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out += c;
                }
        }
    }
    return out;
}

bool send_all(int fd, const char* data, size_t len) {
    while (len > 0) {
        ssize_t n = ::send(fd, data, len, MSG_NOSIGNAL);
        if (n > 0) {
            data += n;
            len -= static_cast<size_t>(n);
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else {
            return false;
        }
    }
    return true;
}

void reply_simple(int fd, int code, const char* reason, const std::string& body, const char* content_type = "text/plain") {
    std::ostringstream os;
    os << "HTTP/1.1 " << code << " " << reason << "\r\n"
       << "Content-Type: " << content_type << "\r\n"
       << "Content-Length: " << body.size() << "\r\n"
       << "Connection: close\r\n\r\n"
       << body;
    std::string msg = os.str();
    send_all(fd, msg.data(), msg.size());
}

std::string hosts_json() {
    std::lock_guard<std::mutex> lock(g_host_mutex);
    std::ostringstream os;
    os << "{";
    bool first = true;
    auto append = [&](const std::string& name, const HostCounter& counter) {
        if (!first) os << ",";
        first = false;
        os << "\"" << json_escape(name) << "\":{"
           << "\"connections\":" << counter.connections.load()
           << ",\"errors\":" << counter.errors.load()
           << ",\"bytes_up\":" << counter.bytes_up.load()
           << ",\"bytes_down\":" << counter.bytes_down.load()
           << "}";
    };
    for (const auto& entry : g_hosts) append(entry.first, *entry.second);
    if (g_host_other_used) append("_other", *g_host_other);
    os << "}";
    return os.str();
}

std::string status_body() {
    Config cfg = load_config();
    auto now = std::chrono::steady_clock::now();
    auto uptime = std::chrono::duration_cast<std::chrono::seconds>(now - g_started).count();
    std::ostringstream os;
    // Stage paths are owned by the host. Return progress, never arbitrary file content.
    std::istringstream stage(read_small(g_home + "/.zh/status", 1024));
    std::string stage_name, epoch, total, progress_file;
    std::getline(stage, stage_name, '|');
    std::getline(stage, epoch, '|');
    std::getline(stage, total, '|');
    std::getline(stage, progress_file);
    uint64_t downloaded = 0;
    struct stat progress {};
    if (progress_file.compare(0, (g_home + "/.zh/downloads/").size(), g_home + "/.zh/downloads/") == 0 &&
        progress_file.find("/../") == std::string::npos && ::stat(progress_file.c_str(), &progress) == 0 && S_ISREG(progress.st_mode)) {
        downloaded = static_cast<uint64_t>(progress.st_size);
    }
    const bool numeric_total = !total.empty() && total.size() < 16 && std::all_of(total.begin(), total.end(), [](unsigned char c) { return std::isdigit(c); });
    const std::string proof_path = g_home + "/.zh/route-proof.json";
    const std::string proof = read_small(proof_path, 2048);
    struct stat proof_stat {};
    const long long now_s = static_cast<long long>(std::time(nullptr));
    const bool proof_file_fresh = ::stat(proof_path.c_str(), &proof_stat) == 0 &&
        now_s >= proof_stat.st_mtime && now_s - proof_stat.st_mtime < 120;
    const long long checked_at = json_integer_value(proof, "checked_at");
    const bool proof_time_fresh = checked_at > 0 && now_s >= checked_at && now_s - checked_at <= 120;
    const std::string proof_source = json_string_value(proof, "source");
    const bool verified = cfg.mode == "warp" && proof_file_fresh && proof_time_fresh &&
        proof.find("\"verified\":true") != std::string::npos && looks_like_ipv6(proof_source);
    os << "{"
       << "\"ok\":true,"
       << "\"name\":\"zh_lane\","
       << "\"mode\":\"" << json_escape(cfg.mode) << "\","
       << "\"strict\":" << (cfg.strict ? "true" : "false") << ","
       << "\"paused\":" << (cfg.paused ? "true" : "false") << ","
       << "\"tunnel_verified\":" << (verified ? "true" : "false") << ","
       << "\"proof_at\":" << (verified ? checked_at : 0) << ","
       << "\"proof_source\":\"" << json_escape(verified ? proof_source : std::string()) << "\","
       << "\"active\":" << g_active.load() << ","
       << "\"capacity\":" << kMaxClients << ","
       << "\"host_stage\":\"" << json_escape(stage_name) << "\","
       << "\"downloaded_bytes\":" << downloaded << ","
       << "\"download_total\":" << (numeric_total ? total : "0") << ","
       << "\"uptime_s\":" << uptime << ","
       << "\"connections\":" << g_connections.load() << ","
       << "\"bytes_up\":" << g_bytes_up.load() << ","
       << "\"bytes_down\":" << g_bytes_down.load() << ","
       << "\"errors\":" << g_errors.load() << ","
       << "\"hosts\":" << hosts_json()
       << "}";
    return os.str();
}

bool pinned_host(const std::string& host) {
    for (const std::string root : {"opencode.ai", "opencode.com"}) {
        if (host == root || (host.size() > root.size() &&
            host.compare(host.size() - root.size() - 1, root.size() + 1, "." + root) == 0)) return true;
    }
    return false;
}

bool parse_authority(const std::string& target, std::string& host, std::string& port) {
    if (target.empty()) return false;
    if (target.front() == '[') {
        const size_t end = target.find(']');
        if (end == std::string::npos || end + 2 >= target.size() || target[end + 1] != ':') return false;
        host = target.substr(1, end - 1);
        struct in6_addr address {};
        if (::inet_pton(AF_INET6, host.c_str(), &address) != 1) return false;
        port = target.substr(end + 2);
    } else {
        const size_t colon = target.find(':');
        if (colon == std::string::npos || colon == 0 || target.find(':', colon + 1) != std::string::npos) return false;
        host = target.substr(0, colon);
        if (host.size() > 253 || !std::all_of(host.begin(), host.end(), [](unsigned char c) {
            return std::isalnum(c) || c == '.' || c == '-';
        })) return false;
        std::transform(host.begin(), host.end(), host.begin(), [](unsigned char c) { return std::tolower(c); });
        if (host.back() == '.') host.pop_back();
        if (host.empty()) return false;
        port = target.substr(colon + 1);
    }
    if (port.empty() || port.size() > 5 || !std::all_of(port.begin(), port.end(), [](unsigned char c) { return std::isdigit(c); })) return false;
    const int number = std::stoi(port);
    return number > 0 && number <= 65535;
}

void write_lane_proof(const std::string& source) {
    const std::string path = g_home + "/.zh/lane-proof.json";
    std::ofstream out(path + ".new", std::ios::trunc);
    if (!out) return;
    out << "{\"source\":\"" << json_escape(source) << "\",\"target\":\"cloudflare.com:443\",\"at\":"
        << static_cast<long long>(std::time(nullptr)) << "}";
    out.close();
    if (out) ::rename((path + ".new").c_str(), path.c_str());
}

int connect_target(const std::string& host, const std::string& port, bool ipv6_only, std::string& error) {
    struct sockaddr_in6 tunnel_source {};
    bool source_found = false;
    if (ipv6_only) {
        struct ifaddrs* interfaces = nullptr;
        if (::getifaddrs(&interfaces) == 0) {
            for (auto* item = interfaces; item; item = item->ifa_next) {
                if (!item->ifa_addr || item->ifa_addr->sa_family != AF_INET6 || !item->ifa_name ||
                    std::string(item->ifa_name).compare(0, 3, "tun") != 0) continue;
                const auto* source = reinterpret_cast<struct sockaddr_in6*>(item->ifa_addr);
                if (IN6_IS_ADDR_LINKLOCAL(&source->sin6_addr) || IN6_IS_ADDR_LOOPBACK(&source->sin6_addr)) continue;
                tunnel_source = *source;
                tunnel_source.sin6_port = 0;
                source_found = true;
                break;
            }
            ::freeifaddrs(interfaces);
        }
        if (!source_found) { error = "WARP IPv6 requires an available tunnel source address"; return -1; }
    }
    struct addrinfo hints {};
    hints.ai_family = ipv6_only ? AF_INET6 : AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;
    hints.ai_flags = AI_NUMERICSERV;
    struct addrinfo* res = nullptr;
    int rc = ::getaddrinfo(host.c_str(), port.c_str(), &hints, &res);
    if (rc != 0) {
        error = std::string("resolve failed: ") + gai_strerror(rc);
        return -1;
    }
    int out = -1;
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(kConnectTimeoutMs);
    for (struct addrinfo* ai = res; ai != nullptr && out < 0; ai = ai->ai_next) {
        const auto remaining = std::chrono::duration_cast<std::chrono::milliseconds>(deadline - std::chrono::steady_clock::now()).count();
        if (remaining <= 0) { error = "connect deadline exceeded"; break; }
        int fd = ::socket(ai->ai_family, ai->ai_socktype, ai->ai_protocol);
        if (fd < 0) continue;
        // A missing tunnel must never silently use the carrier's IPv6 address.
        if (ipv6_only && ::bind(fd, reinterpret_cast<struct sockaddr*>(&tunnel_source), sizeof(tunnel_source)) != 0) {
            error = "could not bind to the tunnel IPv6 source";
            ::close(fd);
            continue;
        }
        int one = 1;
        ::setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
        // Non-blocking connect with a bounded timeout.
        int flags = ::fcntl(fd, F_GETFL, 0);
        if (flags < 0 || ::fcntl(fd, F_SETFL, flags | O_NONBLOCK) < 0) { ::close(fd); continue; }
        int cr = ::connect(fd, ai->ai_addr, ai->ai_addrlen);
        if (cr < 0 && errno == EINPROGRESS) {
            struct pollfd pfd {};
            pfd.fd = fd;
            pfd.events = POLLOUT;
            int pr;
            do { pr = ::poll(&pfd, 1, static_cast<int>(remaining)); } while (pr < 0 && errno == EINTR && std::chrono::steady_clock::now() < deadline);
            if (pr > 0) {
                int soerr = 0;
                socklen_t sl = sizeof(soerr);
                cr = ::getsockopt(fd, SOL_SOCKET, SO_ERROR, &soerr, &sl) == 0 && soerr == 0 ? 0 : -1;
                if (soerr) errno = soerr;
            } else {
                if (pr == 0) errno = ETIMEDOUT;
                cr = -1;
            }
        }
        if (cr == 0) {
            ::fcntl(fd, F_SETFL, flags);
            // Record the actual tunnel source for the route-proof check. A
            // trace that says warp=on is not enough if the host already uses
            // WARP outside this app.
            if (ipv6_only && host == "cloudflare.com" && port == "443") {
                struct sockaddr_in6 local {};
                socklen_t local_len = sizeof(local);
                if (::getsockname(fd, reinterpret_cast<struct sockaddr*>(&local), &local_len) == 0) {
                    char text[INET6_ADDRSTRLEN] {};
                    if (::inet_ntop(AF_INET6, &local.sin6_addr, text, sizeof(text))) write_lane_proof(text);
                }
            }
            struct timeval timeout {};
            timeout.tv_sec = 30;
            ::setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
            out = fd;
        } else {
            error = std::string("connect ") + host + ":" + port + " failed: " + std::strerror(errno);
            ::close(fd);
        }
    }
    ::freeaddrinfo(res);
    return out;
}

void relay(int a, int b, const std::shared_ptr<HostCounter>& host) {
    struct pollfd pfds[2];
    pfds[0].fd = a;
    pfds[1].fd = b;
    bool open_a = true, open_b = true;
    char buf[kBufSize];
    while (open_a || open_b) {
        pfds[0].events = open_a ? POLLIN : 0;
        pfds[1].events = open_b ? POLLIN : 0;
        int pr = ::poll(pfds, 2, 30000);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pr == 0) continue;  // idle tunnel; keep both sides open
        for (int i = 0; i < 2; ++i) {
            if (pfds[i].fd < 0 || !(pfds[i].revents & (POLLIN | POLLHUP | POLLERR))) continue;
            int src = pfds[i].fd;
            // pollfd becomes -1 after read EOF; its socket still accepts writes.
            int dst = i == 0 ? b : a;
            bool& src_open = i == 0 ? open_a : open_b;
            bool& dst_open = i == 0 ? open_b : open_a;
            ssize_t n = ::recv(src, buf, sizeof(buf), 0);
            if (n > 0) {
                if (i == 1) {
                    g_bytes_down += static_cast<uint64_t>(n);
                    if (host) host->bytes_down += static_cast<uint64_t>(n);
                } else {
                    g_bytes_up += static_cast<uint64_t>(n);
                    if (host) host->bytes_up += static_cast<uint64_t>(n);
                }
                if (!send_all(dst, buf, static_cast<size_t>(n))) {
                    open_a = open_b = false;
                    break;
                }
            } else if (n == 0) {
                src_open = false;
                if (dst_open) ::shutdown(dst, SHUT_WR);
                pfds[i].fd = -1;
            } else if (errno != EINTR && errno != EAGAIN) {
                open_a = open_b = false;
                break;
            }
        }
    }
}

void handle_client(int client) {
    g_connections++;
    struct timeval tv {};
    tv.tv_sec = 20;
    ::setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    tv.tv_sec = 30;
    ::setsockopt(client, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    std::string req;
    char buf[4096];
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(kHeaderTimeoutMs);
    while (req.find("\r\n\r\n") == std::string::npos && req.size() < kMaxHeader) {
        const auto remaining = std::chrono::duration_cast<std::chrono::milliseconds>(deadline - std::chrono::steady_clock::now()).count();
        struct pollfd readable {client, POLLIN, 0};
        if (remaining <= 0 || ::poll(&readable, 1, static_cast<int>(remaining)) <= 0) {
            reply_simple(client, 408, "Request Timeout", "header deadline exceeded\n");
            ::close(client);
            return;
        }
        ssize_t n = ::recv(client, buf, sizeof(buf), 0);
        if (n <= 0) break;
        req.append(buf, static_cast<size_t>(n));
    }
    if (req.empty()) {
        ::close(client);
        return;
    }
    const size_t header_end = req.find("\r\n\r\n");
    if (header_end == std::string::npos || header_end + 4 > kMaxHeader) {
        reply_simple(client, req.size() >= kMaxHeader ? 431 : 400, "Bad Request", "incomplete or oversized header\n");
        ::close(client);
        return;
    }
    size_t line_end = req.find("\r\n");
    std::string line = req.substr(0, line_end == std::string::npos ? req.size() : line_end);
    std::istringstream ls(line);
    std::string method, target, version, extra;
    ls >> method >> target >> version;
    if ((version != "HTTP/1.1" && version != "HTTP/1.0") || (ls >> extra)) {
        reply_simple(client, 400, "Bad Request", "invalid request line\n");
        ::close(client);
        return;
    }

    if (method == "GET" && target == "/__zh/status") {
        reply_simple(client, 200, "OK", status_body(), "application/json");
        ::close(client);
        return;
    }
    if (method != "CONNECT") {
        reply_simple(client, 405, "Method Not Allowed", "zh_lane speaks CONNECT and /__zh/status only\n");
        ::close(client);
        return;
    }

    std::string host, port;
    if (!parse_authority(target, host, port)) {
        reply_simple(client, 400, "Bad Request", "bad CONNECT target\n");
        ::close(client);
        return;
    }

    const Config cfg = load_config();
    if (cfg.paused || (cfg.mode != "direct" && cfg.mode != "warp") ||
        (cfg.strict && pinned_host(host) && cfg.mode != "warp")) {
        reply_simple(client, 503, "Service Unavailable", "lane paused or requested route unavailable\n");
        ::close(client);
        return;
    }
    const auto host_count = host_counter(host);
    host_count->connections += 1;
    std::string err;
    int upstream = connect_target(host, port, cfg.mode == "warp" && (pinned_host(host) || host == "cloudflare.com"), err);
    if (upstream < 0) {
        g_errors++;
        host_count->errors += 1;
        if (cfg.strict) {
            reply_simple(client, 502, "Bad Gateway", "strict mode: " + err + "\n");
        } else {
            reply_simple(client, 502, "Bad Gateway", err + "\n");
        }
        ::close(client);
        return;
    }
    const char* ok = "HTTP/1.1 200 Connection Established\r\n\r\n";
    if (!send_all(client, ok, std::strlen(ok))) {
        ::close(upstream);
        ::close(client);
        return;
    }
    // CONNECT clients may pipeline TLS bytes with the headers. Never discard them.
    const size_t payload = header_end + 4;
    if (req.size() > payload) {
        const size_t count = req.size() - payload;
        if (!send_all(upstream, req.data() + payload, count)) {
            host_count->errors += 1;
            ::close(upstream);
            ::close(client);
            return;
        }
        g_bytes_up += count;
        host_count->bytes_up += count;
    }
    struct timeval none {};
    ::setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, &none, sizeof(none));
    relay(client, upstream, host_count);
    ::close(upstream);
    ::close(client);
}

}  // namespace

int main(int argc, char** argv) {
    std::signal(SIGPIPE, SIG_IGN);
    g_started = std::chrono::steady_clock::now();
    g_home = home_dir();

    int port = kDefaultPort;
    if (argc > 1) {
        int parsed = std::atoi(argv[1]);
        if (parsed > 0 && parsed < 65536) port = parsed;
    }

    int srv = ::socket(AF_INET, SOCK_STREAM, 0);
    if (srv < 0) {
        std::perror("socket");
        return 1;
    }
    int one = 1;
    ::setsockopt(srv, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in addr {};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = htons(static_cast<uint16_t>(port));
    if (::bind(srv, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) < 0) {
        std::perror("bind");
        ::close(srv);
        return 1;
    }
    if (::listen(srv, 128) < 0) {
        std::perror("listen");
        ::close(srv);
        return 1;
    }
    std::fprintf(stderr, "zh_lane: listening on 127.0.0.1:%d\n", port);
    std::fflush(stderr);

    for (;;) {
        int client = ::accept(srv, nullptr, nullptr);
        if (client < 0) {
            if (errno == EINTR) continue;
            std::perror("accept");
            break;
        }
        if (g_active.fetch_add(1) >= kMaxClients) {
            g_active--;
            reply_simple(client, 503, "Service Unavailable", "lane connection capacity reached\n");
            ::close(client);
            continue;
        }
        try {
            std::thread([client] {
                try { handle_client(client); } catch (...) { ::close(client); g_errors++; }
                g_active--;
            }).detach();
        } catch (...) {
            g_active--;
            ::close(client);
        }
    }
    ::close(srv);
    return 0;
}
