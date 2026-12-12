#include "queue.hpp"

#include <algorithm>
#include <array>
#include <stdexcept>
#include <sys/random.h>

namespace monitor {
namespace {

constexpr char hex[] = "0123456789abcdef";
constexpr char b64[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

std::string base64(std::string_view text) {
    std::string output;
    for (std::size_t i = 0; i < text.size(); i += 3) {
        const unsigned a = static_cast<unsigned char>(text[i]);
        const unsigned b = i + 1 < text.size() ? static_cast<unsigned char>(text[i + 1]) : 0;
        const unsigned c = i + 2 < text.size() ? static_cast<unsigned char>(text[i + 2]) : 0;
        output.push_back(b64[a >> 2]);
        output.push_back(b64[((a & 3U) << 4) | (b >> 4)]);
        output.push_back(i + 1 < text.size() ? b64[((b & 15U) << 2) | (c >> 6)] : '=');
        output.push_back(i + 2 < text.size() ? b64[c & 63U] : '=');
    }
    return output;
}

struct Codepoint {
    unsigned value;
    unsigned bytes;
    bool invalid;
};

Codepoint next(std::string_view text) {
    const auto first = static_cast<unsigned char>(text.front());
    if (first < 128) return {first, 1, false};
    unsigned bytes = first >= 0xf0 ? 4 : first >= 0xe0 ? 3 : 2;
    if (first < 0xc2 || first >= 0xf5 || text.size() < bytes) return {0xfffd, 1, true};
    unsigned value = first & (0x7fU >> bytes);
    for (unsigned i = 1; i < bytes; ++i) {
        const auto continuation = static_cast<unsigned char>(text[i]);
        if ((continuation & 0xc0U) != 0x80U) return {0xfffd, 1, true};
        value = (value << 6) | (continuation & 0x3fU);
    }
    if ((bytes == 3 && value < 0x800) || (bytes == 4 && value < 0x10000) ||
        (value >= 0xd800 && value <= 0xdfff) || value > 0x10ffff) return {0xfffd, 1, true};
    return {value, bytes, false};
}

bool needsEscape(unsigned ch) {
    return ch < 32 || ch == 127 || ch == 0x2028 || ch == 0x2029 || ch == '"' || ch == '\\';
}

void appendEscape(std::string& text, unsigned ch) {
    text += "\\u";
    for (const auto shift : {12, 8, 4, 0}) text.push_back(hex[(ch >> shift) & 15U]);
}

std::string quoteAscii(std::string_view value) {
    std::string text = "\"";
    for (unsigned char ch : value) {
        if (needsEscape(ch)) appendEscape(text, ch);
        else text.push_back(static_cast<char>(ch));
    }
    return text + '"';
}

void textField(std::string& json, const std::string& label, std::string_view raw,
               std::size_t limit, std::size_t budget, bool& truncated) {
    if (raw.empty()) return;
    std::string escaped;
    std::size_t consumed = 0;
    std::size_t decoded = 0;
    bool lossy = false;
    while (consumed < raw.size()) {
        const auto ch = next(raw.substr(consumed));
        const auto decodedSize = ch.invalid ? 3 : ch.bytes;
        const auto escapedSize = needsEscape(ch.value) ? 6 : decodedSize;
        const bool needsB64 = lossy || ch.invalid;
        const auto b64Size = needsB64 ? (consumed + ch.bytes + 2) / 3 * 4 + 80 : 0;
        if (consumed + ch.bytes > limit || decoded + decodedSize > limit ||
            escaped.size() + escapedSize + b64Size > budget) break;
        decoded += decodedSize;
        lossy = needsB64;
        if (ch.invalid) escaped += "\xEF\xBF\xBD";
        else if (needsEscape(ch.value)) appendEscape(escaped, ch.value);
        else escaped.append(raw.substr(consumed, ch.bytes));
        consumed += ch.bytes;
    }
    truncated |= consumed < raw.size();
    json += ",\"" + label + "\":\"" + escaped + '"';
    if (lossy) json += ",\"" + label + "B64\":\"" + base64(raw.substr(0, consumed)) +
                        "\",\"" + label + "Lossy\":true";
}

// The recovery prefix contains only helper-generated values and is read without
// interpreting the tail, which may contain untrusted strings.
std::string header(const std::string& eventId, const std::string& transfer, const std::string& type,
                   const std::string& state, const std::string& cause, const std::string& time) {
    return "{\"schema\":1,\"eventId\":" + quoteAscii(eventId) + ",\"transferId\":" + quoteAscii(transfer) +
           ",\"type\":" + quoteAscii(type) + ",\"state\":" + quoteAscii(state) +
           ",\"cause\":" + quoteAscii(cause) + ",\"occurredAt\":" + quoteAscii(time);
}

} // namespace

std::string uuid() {
    std::array<unsigned char, 16> bytes{};
    if (getrandom(bytes.data(), bytes.size(), 0) != static_cast<ssize_t>(bytes.size())) throw std::runtime_error("getrandom");
    bytes[6] = static_cast<unsigned char>((bytes[6] & 15U) | 64U);
    bytes[8] = static_cast<unsigned char>((bytes[8] & 63U) | 128U);
    std::string result;
    for (std::size_t i = 0; i < bytes.size(); ++i) {
        if (i == 4 || i == 6 || i == 8 || i == 10) result += '-';
        result += hex[bytes[i] >> 4];
        result += hex[bytes[i] & 15U];
    }
    return result;
}

std::string encodeRecord(const Record& record, const std::string& eventId) {
    auto json = header(eventId, record.transferId, record.type, record.state, record.cause, record.timestamp);
    json += ",\"operation\":" + quoteAscii(record.operation) + ",\"direction\":" + quoteAscii(record.direction) +
            ",\"evidence\":" + quoteAscii(record.evidence);
    bool truncated = false;
    textField(json, "fileName", record.fileName, 255, 1600, truncated);
    textField(json, "program", record.actor.program, 256, 1600, truncated);
    textField(json, "exe", record.actor.exe, 256, 1600, truncated);
    textField(json, "linuxUsername", record.actor.username, 256, 1600, truncated);
    textField(json, "groupId", record.groupId, 64, 64, truncated);
    if (record.size) json += ",\"sizeBytes\":" + std::to_string(*record.size);
    if (record.sourceSize) json += ",\"sourceSizeBytes\":" + std::to_string(*record.sourceSize);
    if (record.fileCount) json += ",\"fileCount\":" + std::to_string(record.fileCount);
    if (json.size() >= maxLine - 3000) throw std::runtime_error("record prefix too large");
    const auto limit = (maxLine - json.size() - 3000) / 3;
    textField(json, "usbPath", record.usbPath, 4096, limit, truncated);
    textField(json, "previousUsbPath", record.previousUsbPath, 4096, limit, truncated);
    textField(json, "homePath", record.homePath, 4096, limit, truncated);
    json += ",\"device\":{\"ambiguous\":";
    json += record.device.ambiguous ? "true" : "false";
    textField(json, "port", record.device.port, 255, 700, truncated);
    textField(json, "vidPid", record.device.vidPid, 9, 60, truncated);
    textField(json, "serial", record.device.serial, 255, 1600, truncated);
    json += '}';
    if (truncated) json += ",\"truncated\":true";
    json += "}\n";
    if (json.size() > maxLine) throw std::runtime_error("record too large");
    return json;
}

std::string encodeLiveItems(const std::vector<LiveItem>& items) {
    std::string array = "[";
    for (const auto& item : items) {
        const auto& record = item.record;
        auto json = "{\"transferId\":" + quoteAscii(record.transferId) + ",\"direction\":" + quoteAscii(record.direction) +
                    ",\"startedAt\":" + quoteAscii(record.timestamp) + ",\"updatedAt\":" + quoteAscii(item.updatedAt) +
                    ",\"bytesDone\":" + std::to_string(record.size.value_or(0)) + ",\"bytesTotal\":" +
                    (record.sourceSize ? std::to_string(*record.sourceSize) : "null");
        bool truncated = false;
        textField(json, "fileName", record.fileName, 255, 1600, truncated);
        textField(json, "program", record.actor.program, 256, 1600, truncated);
        textField(json, "linuxUsername", record.actor.username, 256, 1600, truncated);
        textField(json, "usbPath", record.usbPath, 4096, 4096, truncated);
        textField(json, "homePath", record.homePath, 4096, 4096, truncated);
        json += ",\"device\":{\"ambiguous\":";
        json += record.device.ambiguous ? "true" : "false";
        textField(json, "port", record.device.port, 255, 700, truncated);
        textField(json, "vidPid", record.device.vidPid, 9, 60, truncated);
        textField(json, "serial", record.device.serial, 255, 1600, truncated);
        json += '}';
        if (truncated) json += ",\"truncated\":true";
        json += '}';
        // Reserve room for the snapshot envelope as well as the item separator.
        if (array.size() + json.size() + 128 > 256 * 1024) break;
        if (array.size() > 1) array += ',';
        array += json;
    }
    return array + ']';
}

std::string recoveryLine(const std::string& id, const std::string& time, const std::string& details) {
    return header(uuid(), id, "FINISH", "UNKNOWN", "RESTART", time) + details;
}

} // namespace monitor
