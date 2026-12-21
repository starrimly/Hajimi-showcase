#include "core/QrCodeGenerator.h"

#include <QColor>
#include <algorithm>
#include <array>
#include <cstdint>
#include <functional>
#include <limits>

namespace hajimi {

namespace {

struct EcSpecM {
    int version;
    int totalCodewords;
    int ecPerBlock;
    int group1Blocks;
    int group1DataCw;
    int group2Blocks;
    int group2DataCw;
};

// ISO/IEC 18004 Table 9, Error Correction Level M, Versions 1..25
constexpr std::array<EcSpecM, 25> kSpecsM = {{
    {1, 26, 10, 1, 16, 0, 0},
    {2, 44, 16, 1, 28, 0, 0},
    {3, 70, 26, 1, 44, 0, 0},
    {4, 100, 18, 2, 32, 0, 0},
    {5, 134, 24, 2, 43, 0, 0},
    {6, 172, 16, 4, 27, 0, 0},
    {7, 196, 18, 4, 31, 0, 0},
    {8, 242, 22, 2, 38, 2, 39},
    {9, 292, 22, 3, 36, 2, 37},
    {10, 346, 26, 4, 43, 1, 44},
    {11, 404, 30, 1, 50, 4, 51},
    {12, 466, 22, 6, 36, 2, 37},
    {13, 532, 22, 8, 37, 1, 38},
    {14, 581, 24, 4, 40, 5, 41},
    {15, 655, 24, 5, 41, 5, 42},
    {16, 733, 28, 7, 45, 3, 46},
    {17, 815, 28, 10, 46, 1, 47},
    {18, 901, 26, 9, 43, 4, 44},
    {19, 991, 26, 3, 44, 11, 45},
    {20, 1085, 26, 3, 41, 13, 42},
    {21, 1156, 26, 17, 42, 0, 0},
    {22, 1258, 28, 17, 46, 0, 0},
    {23, 1364, 28, 4, 47, 14, 48},
    {24, 1474, 28, 6, 45, 14, 46},
    {25, 1588, 28, 8, 47, 13, 48},
}};

std::vector<int> alignmentPatternCenters(int version) {
    if (version <= 1) return {};
    const int numAlign = version / 7 + 2;
    const int step = (version == 32) ? 26 : ((version * 4 + numAlign * 2 + 1) / (numAlign * 2 - 2) * 2);
    std::vector<int> result;
    result.push_back(6);
    for (int pos = version * 4 + 10; static_cast<int>(result.size()) < numAlign; pos -= step) {
        result.insert(result.begin() + 1, pos);
    }
    return result;
}

uint8_t gfMul(uint8_t a, uint8_t b) {
    int res = 0;
    for (int i = 7; i >= 0; --i) {
        res = (res << 1) ^ ((res >> 7) * 0x11D);
        res ^= ((b >> i) & 1) * a;
    }
    return static_cast<uint8_t>(res);
}

std::vector<uint8_t> rsGeneratorPoly(int degree) {
    std::vector<uint8_t> poly(static_cast<size_t>(degree), 0);
    poly.back() = 1;
    uint8_t root = 1;
    for (int i = 0; i < degree; ++i) {
        for (size_t j = 0; j < poly.size(); ++j) {
            poly[j] = gfMul(poly[j], root);
            if (j + 1 < poly.size()) {
                poly[j] ^= poly[j + 1];
            }
        }
        root = gfMul(root, 0x02);
    }
    return poly;
}

std::vector<uint8_t> rsComputeRemainder(const std::vector<uint8_t> &data, const std::vector<uint8_t> &gen) {
    std::vector<uint8_t> rem(gen.size(), 0);
    for (uint8_t b : data) {
        const uint8_t factor = b ^ rem[0];
        rem.erase(rem.begin());
        rem.push_back(0);
        for (size_t i = 0; i < gen.size(); ++i) {
            rem[i] ^= gfMul(gen[i], factor);
        }
    }
    return rem;
}

class BitBuffer {
public:
    void appendBits(uint32_t val, int bitCount) {
        for (int i = bitCount - 1; i >= 0; --i) {
            m_bits.push_back(static_cast<uint8_t>((val >> i) & 1U));
        }
    }
    int size() const { return static_cast<int>(m_bits.size()); }
    std::vector<uint8_t> toBytes() const {
        std::vector<uint8_t> out((m_bits.size() + 7) / 8, 0);
        for (size_t i = 0; i < m_bits.size(); ++i) {
            out[i >> 3] = static_cast<uint8_t>((out[i >> 3] << 1) | m_bits[i]);
        }
        return out;
    }

private:
    std::vector<uint8_t> m_bits;
};

struct Grid {
    int size;
    std::vector<uint8_t> modules;
    std::vector<uint8_t> isFunc;

    explicit Grid(int s) : size(s), modules(static_cast<size_t>(s * s), 0), isFunc(static_cast<size_t>(s * s), 0) {}

    void setFunc(int x, int y, bool dark) {
        if (x < 0 || y < 0 || x >= size || y >= size) return;
        const size_t idx = static_cast<size_t>(y * size + x);
        modules[idx] = dark ? 1 : 0;
        isFunc[idx] = 1;
    }

    bool get(int x, int y) const { return modules[static_cast<size_t>(y * size + x)] != 0; }
    bool func(int x, int y) const { return isFunc[static_cast<size_t>(y * size + x)] != 0; }

    void drawFinder(int cx, int cy) {
        for (int dy = -4; dy <= 4; ++dy) {
            for (int dx = -4; dx <= 4; ++dx) {
                const int dist = std::max(std::abs(dx), std::abs(dy));
                const int xx = cx + dx;
                const int yy = cy + dy;
                if (xx >= 0 && xx < size && yy >= 0 && yy < size) {
                    setFunc(xx, yy, dist != 2 && dist != 4);
                }
            }
        }
    }

    void drawAlignment(int cx, int cy) {
        for (int dy = -2; dy <= 2; ++dy) {
            for (int dx = -2; dx <= 2; ++dx) {
                setFunc(cx + dx, cy + dy, std::max(std::abs(dx), std::abs(dy)) != 1);
            }
        }
    }

    void drawFormatBits(int mask) {
        // Level M indicator is 00 (0), combined with 3-bit mask
        const int data = (0 << 3) | mask;
        int rem = data;
        for (int i = 0; i < 10; ++i) {
            rem = (rem << 1) ^ ((rem >> 9) * 0x537);
        }
        const int bits = ((data << 10) | rem) ^ 0x5412;

        for (int i = 0; i <= 5; ++i) setFunc(8, i, ((bits >> i) & 1) != 0);
        setFunc(8, 7, ((bits >> 6) & 1) != 0);
        setFunc(8, 8, ((bits >> 7) & 1) != 0);
        setFunc(7, 8, ((bits >> 8) & 1) != 0);
        for (int i = 9; i < 15; ++i) setFunc(14 - i, 8, ((bits >> i) & 1) != 0);

        for (int i = 0; i < 8; ++i) setFunc(size - 1 - i, 8, ((bits >> i) & 1) != 0);
        for (int i = 8; i < 15; ++i) setFunc(8, size - 15 + i, ((bits >> i) & 1) != 0);
        setFunc(8, size - 8, true);  // Dark module
    }

    void drawVersionBits(int version) {
        if (version < 7) return;
        int rem = version;
        for (int i = 0; i < 12; ++i) {
            rem = (rem << 1) ^ ((rem >> 11) * 0x1F25);
        }
        const int bits = (version << 12) | rem;
        for (int i = 0; i < 18; ++i) {
            const bool dark = ((bits >> i) & 1) != 0;
            const int a = size - 11 + (i % 3);
            const int b = i / 3;
            setFunc(a, b, dark);
            setFunc(b, a, dark);
        }
    }

    void drawFunctionPatterns(int version) {
        for (int i = 0; i < size; ++i) {
            setFunc(6, i, i % 2 == 0);
            setFunc(i, 6, i % 2 == 0);
        }
        drawFinder(3, 3);
        drawFinder(size - 4, 3);
        drawFinder(3, size - 4);

        const std::vector<int> centers = alignmentPatternCenters(version);
        const int n = static_cast<int>(centers.size());
        for (int i = 0; i < n; ++i) {
            for (int j = 0; j < n; ++j) {
                if ((i == 0 && j == 0) || (i == 0 && j == n - 1) || (i == n - 1 && j == 0)) {
                    continue;
                }
                drawAlignment(centers[static_cast<size_t>(i)], centers[static_cast<size_t>(j)]);
            }
        }
        drawFormatBits(0);
        drawVersionBits(version);
    }

    void drawCodewords(const std::vector<uint8_t> &allCw) {
        size_t bitIdx = 0;
        const size_t totalBits = allCw.size() * 8;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < size; ++vert) {
                for (int j = 0; j < 2; ++j) {
                    const int x = right - j;
                    const bool upward = ((right + 1) & 2) == 0;
                    const int y = upward ? (size - 1 - vert) : vert;
                    if (!func(x, y) && bitIdx < totalBits) {
                        const bool dark = ((allCw[bitIdx >> 3] >> (7 - (bitIdx & 7))) & 1) != 0;
                        modules[static_cast<size_t>(y * size + x)] = dark ? 1 : 0;
                        ++bitIdx;
                    }
                }
            }
        }
    }

    void applyMask(int mask) {
        for (int y = 0; y < size; ++y) {
            for (int x = 0; x < size; ++x) {
                if (func(x, y)) continue;
                bool invert = false;
                switch (mask) {
                    case 0: invert = (x + y) % 2 == 0; break;
                    case 1: invert = y % 2 == 0; break;
                    case 2: invert = x % 3 == 0; break;
                    case 3: invert = (x + y) % 3 == 0; break;
                    case 4: invert = (x / 3 + y / 2) % 2 == 0; break;
                    case 5: invert = (x * y) % 2 + (x * y) % 3 == 0; break;
                    case 6: invert = ((x * y) % 2 + (x * y) % 3) % 2 == 0; break;
                    case 7: invert = ((x + y) % 2 + (x * y) % 3) % 2 == 0; break;
                    default: break;
                }
                if (invert) {
                    modules[static_cast<size_t>(y * size + x)] ^= 1;
                }
            }
        }
    }

    int penaltyScore() const {
        int score = 0;
        // Rule 1: Adjacent modules in row/column
        for (int y = 0; y < size; ++y) {
            bool runColor = get(0, y);
            int runLen = 1;
            for (int x = 1; x < size; ++x) {
                if (get(x, y) == runColor) {
                    ++runLen;
                    if (runLen == 5) score += 3;
                    else if (runLen > 5) score += 1;
                } else {
                    runColor = get(x, y);
                    runLen = 1;
                }
            }
        }
        for (int x = 0; x < size; ++x) {
            bool runColor = get(x, 0);
            int runLen = 1;
            for (int y = 1; y < size; ++y) {
                if (get(x, y) == runColor) {
                    ++runLen;
                    if (runLen == 5) score += 3;
                    else if (runLen > 5) score += 1;
                } else {
                    runColor = get(x, y);
                    runLen = 1;
                }
            }
        }
        // Rule 2: 2x2 blocks
        for (int y = 0; y < size - 1; ++y) {
            for (int x = 0; x < size - 1; ++x) {
                const bool c = get(x, y);
                if (c == get(x + 1, y) && c == get(x, y + 1) && c == get(x + 1, y + 1)) {
                    score += 3;
                }
            }
        }
        // Rule 3: 1:1:3:1:1 finder-like patterns with 4 light modules on either side
        const auto hasFinderLikePattern = [](const std::function<bool(int)> &at, int len) {
            constexpr int kPattern[11] = {1, 0, 1, 1, 1, 0, 1, 0, 0, 0, 0};
            for (int start = 0; start + 11 <= len; ++start) {
                bool forward = true;
                bool backward = true;
                for (int k = 0; k < 11; ++k) {
                    if (at(start + k) != (kPattern[k] != 0)) forward = false;
                    if (at(start + k) != (kPattern[10 - k] != 0)) backward = false;
                    if (!forward && !backward) break;
                }
                if (forward || backward) return true;
            }
            return false;
        };
        for (int y = 0; y < size; ++y) {
            if (hasFinderLikePattern([&](int x) { return get(x, y); }, size)) score += 40;
        }
        for (int x = 0; x < size; ++x) {
            if (hasFinderLikePattern([&](int y) { return get(x, y); }, size)) score += 40;
        }
        // Rule 4: Dark/light balance
        int darkCount = 0;
        for (uint8_t m : modules) darkCount += m;
        const int total = size * size;
        const int k = std::abs(darkCount * 20 - total * 10) / total;
        score += k * 10;
        return score;
    }
};

}  // namespace

QrCodeMatrix QrCodeMatrix::encodeText(const QString &text) {
    QrCodeMatrix out;
    const QByteArray payload = text.toUtf8();
    const int byteLen = payload.size();

    // Choose minimal version 1..25 at ECC Level M
    const EcSpecM *chosen = nullptr;
    for (const EcSpecM &spec : kSpecsM) {
        const int dataCwCapacity = spec.group1Blocks * spec.group1DataCw + spec.group2Blocks * spec.group2DataCw;
        const int countBits = (spec.version <= 9) ? 8 : 16;
        const int neededBits = 4 + countBits + byteLen * 8;
        if (neededBits <= dataCwCapacity * 8) {
            chosen = &spec;
            break;
        }
    }
    if (!chosen) {
        return out;
    }

    const int dataCwCapacity = chosen->group1Blocks * chosen->group1DataCw + chosen->group2Blocks * chosen->group2DataCw;
    const int countBits = (chosen->version <= 9) ? 8 : 16;

    BitBuffer bb;
    bb.appendBits(0x4, 4);  // Byte mode indicator
    bb.appendBits(static_cast<uint32_t>(byteLen), countBits);
    for (int i = 0; i < byteLen; ++i) {
        bb.appendBits(static_cast<unsigned char>(payload.at(i)), 8);
    }

    // Terminator (up to 4 zero bits)
    const int capBits = dataCwCapacity * 8;
    const int termBits = std::min(4, capBits - bb.size());
    bb.appendBits(0, termBits);
    // Align to byte boundary
    const int padZeroBits = (8 - (bb.size() % 8)) % 8;
    bb.appendBits(0, padZeroBits);

    std::vector<uint8_t> dataCw = bb.toBytes();
    uint8_t padByte = 0xEC;
    while (static_cast<int>(dataCw.size()) < dataCwCapacity) {
        dataCw.push_back(padByte);
        padByte = (padByte == 0xEC) ? 0x11 : 0xEC;
    }

    // Split into RS blocks and compute ECC
    const std::vector<uint8_t> gen = rsGeneratorPoly(chosen->ecPerBlock);
    std::vector<std::vector<uint8_t>> dataBlocks;
    std::vector<std::vector<uint8_t>> ecBlocks;
    size_t offset = 0;
    auto addGroup = [&](int numBlocks, int cwLen) {
        for (int b = 0; b < numBlocks; ++b) {
            std::vector<uint8_t> blk(dataCw.begin() + static_cast<ptrdiff_t>(offset),
                                     dataCw.begin() + static_cast<ptrdiff_t>(offset + cwLen));
            offset += static_cast<size_t>(cwLen);
            ecBlocks.push_back(rsComputeRemainder(blk, gen));
            dataBlocks.push_back(std::move(blk));
        }
    };
    addGroup(chosen->group1Blocks, chosen->group1DataCw);
    addGroup(chosen->group2Blocks, chosen->group2DataCw);

    // Interleave data codewords, then EC codewords
    std::vector<uint8_t> interleaved;
    interleaved.reserve(static_cast<size_t>(chosen->totalCodewords));
    const int maxDataCw = std::max(chosen->group1DataCw, chosen->group2DataCw);
    for (int i = 0; i < maxDataCw; ++i) {
        for (const auto &blk : dataBlocks) {
            if (i < static_cast<int>(blk.size())) {
                interleaved.push_back(blk[static_cast<size_t>(i)]);
            }
        }
    }
    for (int i = 0; i < chosen->ecPerBlock; ++i) {
        for (const auto &ec : ecBlocks) {
            interleaved.push_back(ec[static_cast<size_t>(i)]);
        }
    }

    const int sz = chosen->version * 4 + 17;
    Grid base(sz);
    base.drawFunctionPatterns(chosen->version);
    base.drawCodewords(interleaved);

    int bestMask = 0;
    int bestPenalty = std::numeric_limits<int>::max();
    Grid bestGrid = base;
    for (int mask = 0; mask < 8; ++mask) {
        Grid candidate = base;
        candidate.applyMask(mask);
        candidate.drawFormatBits(mask);
        const int pen = candidate.penaltyScore();
        if (pen < bestPenalty) {
            bestPenalty = pen;
            bestMask = mask;
            bestGrid = std::move(candidate);
        }
    }
    Q_UNUSED(bestMask);

    out.m_version = chosen->version;
    out.m_size = sz;
    out.m_modules = std::move(bestGrid.modules);
    return out;
}

QImage QrCodeMatrix::toImage(int scale, int quietModules, const QColor &darkColor, const QColor &lightColor) const {
    if (!isValid() || scale <= 0) {
        return {};
    }
    const int totalModules = m_size + quietModules * 2;
    const int imgSize = totalModules * scale;
    QImage img(imgSize, imgSize, QImage::Format_ARGB32);
    img.fill(lightColor);

    const QRgb darkRgb = darkColor.rgba();
    for (int y = 0; y < m_size; ++y) {
        for (int x = 0; x < m_size; ++x) {
            if (!module(x, y)) continue;
            const int px0 = (x + quietModules) * scale;
            const int py0 = (y + quietModules) * scale;
            for (int dy = 0; dy < scale; ++dy) {
                QRgb *scan = reinterpret_cast<QRgb *>(img.scanLine(py0 + dy));
                for (int dx = 0; dx < scale; ++dx) {
                    scan[px0 + dx] = darkRgb;
                }
            }
        }
    }
    return img;
}

}  // namespace hajimi
