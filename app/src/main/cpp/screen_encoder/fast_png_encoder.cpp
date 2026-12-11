// Build 75: encoder PNG nativo rápido para a foto da tela virtual (captureVirtualPng).
// Substitui Bitmap.compress(PNG) (Skia/libpng com filtros pesados) por zlib nível 3
// (deflate_fast) + filtro None por linha. PNG continua válido (RGBA 8 bits) para o
// modelo de visão. Código proposto pelo Gemini e revisado duas vezes; fallback em
// FastPngEncoder.kt cobre qualquer falha daqui (retorno nullptr).
#include <jni.h>
#include <android/bitmap.h>
#include <zlib.h>
#include <algorithm>
#include <cstdint>
#include <cstring>
#include <memory>
#include <new>

namespace {

constexpr uint32_t kMaxDimension = 16384;
constexpr size_t kMaxRawScanlineBytes = 256ULL * 1024ULL * 1024ULL; // 256 MiB

inline void write_be32(uint8_t* dst, uint32_t val) noexcept {
    dst[0] = static_cast<uint8_t>((val >> 24) & 0xFFu);
    dst[1] = static_cast<uint8_t>((val >> 16) & 0xFFu);
    dst[2] = static_cast<uint8_t>((val >> 8) & 0xFFu);
    dst[3] = static_cast<uint8_t>(val & 0xFFu);
}

inline void clear_pending_jni_exception(JNIEnv* env) noexcept {
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

} // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_wangzan101_mika_cap_phone_a11y_FastPngEncoder_nativeEncodeBitmap(
        JNIEnv* env,
        jclass /* clazz */,
        jobject bitmap,
        jboolean is_premultiplied,
        jint compression_level) {
    if (bitmap == nullptr) {
        return nullptr;
    }

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        clear_pending_jni_exception(env);
        return nullptr;
    }

    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        info.width == 0 || info.height == 0 ||
        info.width > kMaxDimension || info.height > kMaxDimension) {
        return nullptr;
    }

    const size_t row_bytes = static_cast<size_t>(info.width) * 4u;
    if (info.stride < row_bytes) {
        return nullptr;
    }

    const size_t raw_size = static_cast<size_t>(info.height) * (1u + row_bytes);
    if (raw_size > kMaxRawScanlineBytes) {
        return nullptr;
    }

    void* locked_pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &locked_pixels) != ANDROID_BITMAP_RESULT_SUCCESS ||
        locked_pixels == nullptr) {
        clear_pending_jni_exception(env);
        return nullptr;
    }

    std::unique_ptr<uint8_t[]> raw_scanlines(new (std::nothrow) uint8_t[raw_size]);
    if (!raw_scanlines) {
        AndroidBitmap_unlockPixels(env, bitmap);
        clear_pending_jni_exception(env);
        return nullptr;
    }

    const auto* src = static_cast<const uint8_t*>(locked_pixels);
    uint8_t* dst = raw_scanlines.get();
    const uint32_t width = info.width;
    const uint32_t height = info.height;
    const size_t stride = info.stride;

    for (uint32_t y = 0; y < height; ++y) {
        *dst++ = 0x00; // Filtro PNG 0 (None)
        const uint8_t* src_row = src + static_cast<size_t>(y) * stride;

        if (!is_premultiplied) {
            std::memcpy(dst, src_row, row_bytes);
        } else {
            // ARGB_8888 guarda alpha pré-multiplicado; PNG exige straight alpha.
            for (uint32_t x = 0; x < width; ++x) {
                const size_t px = static_cast<size_t>(x) * 4u;
                const uint8_t a = src_row[px + 3];
                if (a == 255) {
                    std::memcpy(dst + px, src_row + px, 4);
                } else if (a == 0) {
                    std::memset(dst + px, 0, 4);
                } else {
                    const uint32_t half = a / 2u;
                    dst[px + 0] = static_cast<uint8_t>(std::min<uint32_t>(
                            255u, (static_cast<uint32_t>(src_row[px + 0]) * 255u + half) / a));
                    dst[px + 1] = static_cast<uint8_t>(std::min<uint32_t>(
                            255u, (static_cast<uint32_t>(src_row[px + 1]) * 255u + half) / a));
                    dst[px + 2] = static_cast<uint8_t>(std::min<uint32_t>(
                            255u, (static_cast<uint32_t>(src_row[px + 2]) * 255u + half) / a));
                    dst[px + 3] = a;
                }
            }
        }
        dst += row_bytes;
    }

    AndroidBitmap_unlockPixels(env, bitmap);
    clear_pending_jni_exception(env);

    const int level = std::clamp(static_cast<int>(compression_level), 1, 9);
    uLongf compressed_size = compressBound(static_cast<uLong>(raw_size));
    std::unique_ptr<uint8_t[]> compressed_data(new (std::nothrow) uint8_t[compressed_size]);
    if (!compressed_data) {
        return nullptr;
    }

    const int z_res = compress2(
            compressed_data.get(),
            &compressed_size,
            raw_scanlines.get(),
            static_cast<uLong>(raw_size),
            level
    );

    // Libera scanlines imediatamente antes da alocação na heap Java (pico de RAM menor).
    raw_scanlines.reset();

    if (z_res != Z_OK || compressed_size == 0 || compressed_size > (0x7FFFFFFFUL - 57u)) {
        return nullptr;
    }

    // PNG total: assinatura(8) + IHDR(25) + IDAT(12 + compressed_size) + IEND(12)
    //          = 57 + compressed_size.
    const jsize total_png_size = static_cast<jsize>(57u + compressed_size);
    jbyteArray result = env->NewByteArray(total_png_size);
    if (result == nullptr) {
        clear_pending_jni_exception(env);
        return nullptr;
    }

    // Cabeçalho: Assinatura (8) + IHDR (25) + IDAT header (8) = 41 bytes
    uint8_t header[41];
    static constexpr uint8_t kPngSig[8] = {137, 80, 78, 71, 13, 10, 26, 10};
    std::memcpy(header, kPngSig, 8);

    write_be32(header + 8, 13u);
    std::memcpy(header + 12, "IHDR", 4);
    write_be32(header + 16, width);
    write_be32(header + 20, height);
    header[24] = 8; // Bit depth: 8
    header[25] = 6; // Color type: RGBA
    header[26] = 0; // Compression: Deflate
    header[27] = 0; // Filter: Adaptive
    header[28] = 0; // Interlace: None

    const uLong ihdr_crc = crc32(crc32(0L, Z_NULL, 0), header + 12, 17);
    write_be32(header + 29, static_cast<uint32_t>(ihdr_crc));

    write_be32(header + 33, static_cast<uint32_t>(compressed_size));
    std::memcpy(header + 37, "IDAT", 4);

    // Rodapé: CRC do IDAT (4) + IEND (12) = 16 bytes
    uint8_t footer[16];
    uLong idat_crc = crc32(0L, Z_NULL, 0);
    idat_crc = crc32(idat_crc, reinterpret_cast<const Bytef*>("IDAT"), 4);
    idat_crc = crc32(idat_crc, compressed_data.get(), static_cast<uInt>(compressed_size));
    write_be32(footer, static_cast<uint32_t>(idat_crc));

    write_be32(footer + 4, 0u);
    std::memcpy(footer + 8, "IEND", 4);
    const uLong iend_crc = crc32(crc32(0L, Z_NULL, 0), footer + 8, 4);
    write_be32(footer + 12, static_cast<uint32_t>(iend_crc));

    env->SetByteArrayRegion(result, 0, 41, reinterpret_cast<const jbyte*>(header));
    env->SetByteArrayRegion(
            result,
            41,
            static_cast<jsize>(compressed_size),
            reinterpret_cast<const jbyte*>(compressed_data.get())
    );
    env->SetByteArrayRegion(
            result,
            static_cast<jsize>(41u + compressed_size),
            16,
            reinterpret_cast<const jbyte*>(footer)
    );

    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }

    return result;
}
