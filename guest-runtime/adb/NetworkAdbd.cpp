// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
/*
 * One daemon owns one guest session. AOSP runs the transport and services on its
 * fdevent thread. Only the parent pipe can authorize a signed transport or kick it.
 */
#include <arpa/inet.h>
#include <signal.h>
#include <unistd.h>
#include <atomic>
#include <iostream>
#include <sstream>
#include <thread>
#include <unordered_map>
#include "sysdeps.h"
#include "adb.h"
#include "adb_auth.h"
#include "transport.h"

bool auth_required = true;

namespace {
enum class Phase { Connected, Challenge, Signed, Offered, Authorized };
struct Peer {
    atransport* transport;
    Phase phase = Phase::Connected;
    int attempts = 0;
};
std::unordered_map<TransportId, Peer> peers;
std::atomic<int> active{0};
constexpr int maxPeers = 128;

void report(const char* kind, atransport* t, const std::string& data = {}) {
    std::cout << kind << ' ' << t->id << ' ' << data << std::endl;
}

std::string hex(const std::string& bytes) {
    static constexpr char digits[] = "0123456789abcdef";
    std::string s;
    for (unsigned char b : bytes) {
        s += digits[b >> 4];
        s += digits[b & 15];
    }
    return s;
}

void control(const std::string& line) {
    std::istringstream input(line);
    TransportId id;
    std::string op;
    if (!(input >> op >> id)) return;
    auto it = peers.find(id);
    if (it == peers.end()) return;
    auto& peer = it->second;
    auto* t = peer.transport;
    if (t->kicked()) return;
    if (op == "kick") {
        t->Kick();
    } else if (op == "token" && peer.phase == Phase::Connected) {
        std::string digest;
        input >> digest;
        if (digest.size() != sizeof(t->token) * 2) return t->Kick();
        for (size_t i = 0; i < sizeof(t->token); ++i) {
            t->token[i] = strtol(digest.substr(i * 2, 2).c_str(), nullptr, 16);
        }
        peer.phase = Phase::Challenge;
        auto* p = get_apacket();
        p->msg.command = A_AUTH;
        p->msg.arg0 = ADB_AUTH_TOKEN;
        p->msg.data_length = sizeof(t->token);
        p->payload.assign(t->token, t->token + sizeof(t->token));
        send_packet(p, t);
    } else if (op == "retry" && peer.phase == Phase::Signed) {
        peer.phase = Phase::Connected;
        send_auth_request(t);
    } else if (op == "allow" && (peer.phase == Phase::Offered || peer.phase == Phase::Signed)) {
        peer.phase = Phase::Authorized;
        handle_online(t);
        send_connect(t);
        report("online", t);
    }
}

void acceptPeers(int listener, int port) {
    while (true) {
        sockaddr_in remote{};
        socklen_t length = sizeof(remote);
        unique_fd fd(adb_socket_accept(listener, reinterpret_cast<sockaddr*>(&remote), &length));
        if (fd < 0) {
            if (errno == EINTR || errno == ECONNABORTED) continue;
            _exit(2);
        }
        if (active >= maxPeers) continue;
        char ip[INET_ADDRSTRLEN];
        if (!inet_ntop(AF_INET, &remote.sin_addr, ip, sizeof(ip))) continue;
        close_on_exec(fd.get());
        disable_tcp_nagle(fd.get());
        ++active;
        if (!register_socket_transport(std::move(fd), std::string(ip) + ":" +
                std::to_string(ntohs(remote.sin_port)), port, 1,
                [](atransport*) { return ReconnectResult::Abort; })) --active;
    }
}
}

void transport_opened(atransport* t) {
    peers.emplace(t->id, Peer{t});
    report("open", t, t->serial);
}

void transport_closed(atransport* t) {
    if (peers.erase(t->id)) {
        --active;
        report("close", t);
    }
}

void send_auth_request(atransport* t) {
    auto& peer = peers.at(t->id);
    if (peer.phase != Phase::Connected || ++peer.attempts > 16) return t->Kick();
    report("challenge", t);
}

void verify_signature(atransport* t, const std::string& signature) {
    auto& peer = peers.at(t->id);
    if (peer.phase != Phase::Challenge || signature.size() != 256) return t->Kick();
    peer.phase = Phase::Signed;
    report("signature", t, hex(signature));
}

void adbd_auth_confirm_key(atransport* t) {
    auto& peer = peers.at(t->id);
    if (peer.phase != Phase::Challenge || peer.attempts < 2) return t->Kick();
    peer.phase = Phase::Offered;
    // The optional user@host comment is display metadata, never an identity.
    report("key", t, hex(t->auth_key.substr(0, 1024)));
}

int main(int argc, char** argv) {
    if (argc != 3) return 1;
    signal(SIGPIPE, SIG_IGN);
    umask(0077);
    unique_fd listener(socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0));
    int reuse = 1;
    adb_setsockopt(listener.get(), SOL_SOCKET, SO_REUSEADDR, &reuse, sizeof(reuse));
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    int port = atoi(argv[2]);
    if (port < 1024 || port > 65535 || inet_pton(AF_INET, argv[1], &addr.sin_addr) != 1) return 3;
    addr.sin_port = htons(port);
    if (listener < 0 || bind(listener.get(), reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) ||
            listen(listener.get(), SOMAXCONN)) {
        std::cout << "error " << errno << std::endl;
        return 4;
    }
    init_transport_registration();
    std::thread([&] {
        std::string line;
        while (std::getline(std::cin, line)) {
            fdevent_run_on_main_thread([line] { control(line); });
        }
        _exit(0);
    }).detach();
    std::cout << "ready " << port << std::endl;
    std::thread(acceptPeers, listener.get(), port).detach();
    fdevent_loop();
}
