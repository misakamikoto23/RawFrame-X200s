#include "rawframe_core.h"

#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

namespace {

struct AlignedBuf {
    void* ptr = nullptr;
    size_t bytes = 0;

    explicit AlignedBuf(size_t n) : bytes(n) {
        size_t alloc = ((n + 15u) / 16u) * 16u;
        if (alloc == 0) alloc = 16;
#if defined(_WIN32)
        ptr = _aligned_malloc(alloc, 16);
#else
        if (posix_memalign(&ptr, 16, alloc) != 0) ptr = nullptr;
#endif
        assert(ptr != nullptr);
        std::memset(ptr, 0, alloc);
    }

    ~AlignedBuf() {
#if defined(_WIN32)
        _aligned_free(ptr);
#else
        std::free(ptr);
#endif
    }
};

// Synthesizes a richly textured RGGB Bayer pattern shifted by (sx, sy) RAW pixels.
std::vector<uint16_t> synth_bayer(int w, int h, float sx, float sy) {
    std::vector<uint16_t> out(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            float u = (x - sx) * 0.045f;
            float v = (y - sy) * 0.045f;
            float pattern = 0.42f + 0.18f * std::sin(u * 2.1f + 0.3f * std::cos(v * 1.7f)) +
                            0.14f * std::cos(v * 2.9f - u * 1.3f) +
                            0.08f * std::sin((u + v) * 5.2f) * std::cos((u - v) * 3.7f);
            // Distinct R/G/B channel response so demosaicing and alignment see realistic CFA signal.
            int site = ((y & 1) << 1) | (x & 1);
            float ch = (site == 0) ? 0.92f : (site == 3) ? 0.85f : 1.0f;
            float val = 64.0f + (1023.0f - 64.0f) * std::max(0.05f, std::min(0.92f, pattern * ch));
            out[static_cast<size_t>(y) * w + x] = static_cast<uint16_t>(std::lround(val));
        }
    }
    return out;
}

}  // namespace

int main() {
    // 1. Metadata & argument validation checks
    assert(std::strcmp(rf_core_version_string(), "rawframe-core-1.0.0") == 0);
    assert(rf_core_dimensions_valid(512, 384) == 1);
    assert(rf_core_dimensions_valid(64, 64) == 0);
    assert(rf_core_dimensions_valid(513, 384) == 0);
    assert(rf_core_count_valid(16) == 1);
    assert(rf_core_count_valid(12) == 0);
    assert(rf_core_buffer_bytes(RF_BUF_GRIDS, 512, 384, 16) > 0);
    assert(rf_core_buffer_bytes(RF_BUF_GRIDS, 513, 384, 16) == 0);
    assert(std::strlen(rf_status_message(RF_OK)) > 0);

    // 2. End-to-end 16-frame synthetic Bayer align + 2x stripe merge through C ABI
    constexpr int W = 512;
    constexpr int H = 384;
    constexpr int N = 16;

    // Neutral calibration: black=64, white=1023, WB=1, identity CCM, relExposure=1
    float md[19] = {
        64.f, 64.f, 64.f, 64.f, 1023.f,
        1.f, 1.f, 1.f, 1.f,
        1.f, 0.f, 0.f,
        0.f, 1.f, 0.f,
        0.f, 0.f, 1.f,
        1.f
    };

    std::vector<std::vector<uint16_t>> frames(N);
    std::vector<float> metadata_flat(static_cast<size_t>(N) * 19);
    std::vector<const uint16_t*> frame_ptrs(N);
    for (int i = 0; i < N; ++i) {
        float sx = (i == 0) ? 0.0f : ((i % 4) - 1.5f) * 0.45f;
        float sy = (i == 0) ? 0.0f : ((i / 4) - 1.5f) * 0.45f;
        frames[i] = synth_bayer(W, H, sx, sy);
        frame_ptrs[i] = frames[i].data();
        std::memcpy(metadata_flat.data() + i * 19, md, sizeof(md));
    }

    size_t grid_bytes = rf_core_buffer_bytes(RF_BUF_GRIDS, W, H, N);
    size_t align_bytes = rf_core_buffer_bytes(RF_BUF_ALIGN_SCRATCH, W, H, N);
    size_t merge_bytes = rf_core_buffer_bytes(RF_BUF_MERGE_SCRATCH, W, H, N);
    AlignedBuf grids(grid_bytes);
    AlignedBuf align_scratch(align_bytes);
    AlignedBuf merge_scratch(merge_bytes);

    rf_frame_desc_t ref_desc{W, H, W * 2, 10, RF_CFA_RGGB, frames[0].data(), md};

    // Verify invalid stride rejection
    rf_frame_desc_t bad_stride = ref_desc;
    bad_stride.row_stride_bytes = W * 2 + 4;
    assert(rf_core_align_frame(&ref_desc, &bad_stride, N, 1, grids.ptr, grid_bytes,
                               align_scratch.ptr, align_bytes, nullptr, nullptr) == RF_ERR_UNSUPPORTED_STRIDE);

    int matched = 1;
    for (int i = 1; i < N; ++i) {
        rf_frame_desc_t src_desc{W, H, 0, 10, RF_CFA_RGGB, frames[i].data(), md};
        rf_align_stats_t stats{};
        rf_status_t st = rf_core_align_frame(
            &ref_desc, &src_desc, N, i,
            grids.ptr, grid_bytes,
            align_scratch.ptr, align_bytes,
            nullptr, &stats
        );
        assert(st == RF_OK);
        assert(stats.valid == 1);
        assert(stats.inliers > 0);
        matched++;
    }
    assert(matched == N);

    constexpr int ROWS = 32;
    std::vector<uint16_t> rgb16(static_cast<size_t>(W) * 2 * ROWS * 2 * 3, 0);
    int32_t supported = 0;
    rf_status_t merge_st = rf_core_merge_stripe(
        frame_ptrs.data(),
        grids.ptr, grid_bytes,
        metadata_flat.data(),
        N, W, H, RF_CFA_RGGB,
        64, ROWS, 0,
        merge_scratch.ptr, merge_bytes,
        rgb16.data(), rgb16.size() * sizeof(uint16_t),
        &supported
    );
    assert(merge_st == RF_OK);
    assert(supported > 0);

    long long nonzero = 0;
    for (uint16_t v : rgb16) {
        if (v > 0) nonzero++;
    }
    assert(nonzero > static_cast<long long>(rgb16.size() / 2));

    std::printf("CoreAbiTest PASS: %s (%d/%d aligned, %d supported output pixels)\n",
                rf_core_version_string(), matched, N, supported);
    return 0;
}
