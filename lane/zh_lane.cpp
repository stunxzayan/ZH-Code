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
// Run:    ./zh_lane [port]      default port 41988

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
#include <mutex>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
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

namespace {

constexpr int kDefaultPort = 41988;
constexpr size_t kBufSize = 65536;
constexpr int kConnectTimeoutMs = 10000;

std::atomic<uint64_t> g_connections{0};
std::atomic<uint64_t> g_bytes_up{0};
std::atomic<uint64_t> g_bytes_down{0};
std::atomic<uint64_t> g_errors{0};
std::chrono::steady_clock::time_point g_started;
std::string g_home;

std::string home_dir() {
    const char* h = std::getenv("HOME");
    return h && *h ? std::string(h) : std::string("/data/data/com.termux/files/home");
}

bool file_exists(const std::string& path) {
    struct stat st {};
    return ::stat(path.c_str(), &st) == 0;
}

std::string read_small(const std::string& path, size_t max_len = 512) {
    std::ifstream in(path);
    if (!in) return "";
    std::string out;
    std::getline(in, out);
    if (out.size() > max_len) out.resize(max_len);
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

struct Config {
    std::string mode = "warp";
    bool strict = false;
};

Config load_config() {
    Config cfg;
    std::string raw = read_small(g_home + "/.zh/egress_mode.json", 4096);
    std::string mode = json_string_value(raw, "mode");
    if (!mode.empty()) cfg.mode = mode;
    cfg.strict = file_exists(g_home + "/.zh/strict_proxy.flag");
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

std::string status_body() {
    Config cfg = load_config();
    auto now = std::chrono::steady_clock::now();
    auto uptime = std::chrono::duration_cast<std::chrono::seconds>(now - g_started).count();
    std::ostringstream os;
    os << "{"
       << "\"ok\":true,"
       << "\"name\":\"zh_lane\","
       << "\"mode\":\"" << json_escape(cfg.mode) << "\","
       << "\"strict\":" << (cfg.strict ? "true" : "false") << ","
       << "\"uptime_s\":" << uptime << ","
       << "\"connections\":" << g_connections.load() << ","
       << "\"bytes_up\":" << g_bytes_up.load() << ","
       << "\"bytes_down\":" << g_bytes_down.load() << ","
       << "\"errors\":" << g_errors.load()
       << "}";
    return os.str();
}

int connect_target(const std::string& host, const std::string& port, std::string& error) {
    struct addrinfo hints {};
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;
    struct addrinfo* res = nullptr;
    int rc = ::getaddrinfo(host.c_str(), port.c_str(), &hints, &res);
    if (rc != 0) {
        error = std::string("resolve failed: ") + gai_strerror(rc);
        return -1;
    }
    int out = -1;
    for (struct addrinfo* ai = res; ai != nullptr && out < 0; ai = ai->ai_next) {
        int fd = ::socket(ai->ai_family, ai->ai_socktype, ai->ai_protocol);
        if (fd < 0) continue;
        int one = 1;
        ::setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
        // Non-blocking connect with a bounded timeout.
        int flags = ::fcntl(fd, F_GETFL, 0);
        ::fcntl(fd, F_SETFL, flags | O_NONBLOCK);
        int cr = ::connect(fd, ai->ai_addr, ai->ai_addrlen);
        if (cr < 0 && errno == EINPROGRESS) {
            struct pollfd pfd {};
            pfd.fd = fd;
            pfd.events = POLLOUT;
            int pr = ::poll(&pfd, 1, kConnectTimeoutMs);
            if (pr > 0) {
                int soerr = 0;
                socklen_t sl = sizeof(soerr);
                ::getsockopt(fd, SOL_SOCKET, SO_ERROR, &soerr, &sl);
                cr = soerr == 0 ? 0 : -1;
            } else {
                cr = -1;
            }
        }
        if (cr == 0) {
            ::fcntl(fd, F_SETFL, flags);
            out = fd;
        } else {
            error = std::string("connect ") + host + ":" + port + " failed: " + std::strerror(errno);
            ::close(fd);
        }
    }
    ::freeaddrinfo(res);
    return out;
}

void relay(int a, int b) {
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
            int dst = pfds[1 - i].fd;
            bool& src_open = i == 0 ? open_a : open_b;
            bool& dst_open = i == 0 ? open_b : open_a;
            ssize_t n = ::recv(src, buf, sizeof(buf), 0);
            if (n > 0) {
                if (i == 1) g_bytes_down += static_cast<uint64_t>(n);
                else g_bytes_up += static_cast<uint64_t>(n);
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
    while (req.find("\r\n\r\n") == std::string::npos && req.size() < 16384) {
        ssize_t n = ::recv(client, buf, sizeof(buf), 0);
        if (n <= 0) break;
        req.append(buf, static_cast<size_t>(n));
    }
    if (req.empty()) {
        ::close(client);
        return;
    }
    size_t line_end = req.find("\r\n");
    std::string line = req.substr(0, line_end == std::string::npos ? req.size() : line_end);
    std::istringstream ls(line);
    std::string method, target, version;
    ls >> method >> target >> version;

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
    if (!target.empty() && target.front() == '[') {
        size_t close = target.find(']');
        if (close != std::string::npos) {
            host = target.substr(1, close - 1);
            if (close + 1 < target.size() && target[close + 1] == ':') port = target.substr(close + 2);
        }
    } else {
        size_t colon = target.rfind(':');
        if (colon != std::string::npos) {
            host = target.substr(0, colon);
            port = target.substr(colon + 1);
        } else {
            host = target;
        }
    }
    if (port.empty()) port = "443";
    if (host.empty()) {
        reply_simple(client, 400, "Bad Request", "bad CONNECT target\n");
        ::close(client);
        return;
    }

    std::string err;
    int upstream = connect_target(host, port, err);
    if (upstream < 0) {
        g_errors++;
        Config cfg = load_config();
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
    struct timeval none {};
    ::setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, &none, sizeof(none));
    ::setsockopt(client, SOL_SOCKET, SO_SNDTIMEO, &none, sizeof(none));
    relay(client, upstream);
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
        std::thread(handle_client, client).detach();
    }
    ::close(srv);
    return 0;
}
