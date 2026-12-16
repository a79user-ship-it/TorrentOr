// JNI bridge to MediaArea's MediaInfoLib: returns the same text report as the
// MediaInfo program (what ruTorrent's mediainfo plugin shows).
#include <jni.h>
#include <string>
#include <vector>
#include "MediaInfo/MediaInfo.h"

using namespace MediaInfoLib;

// MediaInfoLib (unicode build) uses std::wstring; JNI uses UTF-16 code units.
static std::wstring utf16ToWide(const jchar* s, jsize n) {
    std::wstring out;
    out.reserve(n);
    for (jsize i = 0; i < n; i++) {
        uint32_t c = s[i];
        if (c >= 0xD800 && c <= 0xDBFF && i + 1 < n && s[i + 1] >= 0xDC00 && s[i + 1] <= 0xDFFF) {
            c = 0x10000 + ((c - 0xD800) << 10) + (s[i + 1] - 0xDC00);
            i++;
        }
        out.push_back((wchar_t) c);
    }
    return out;
}

static std::vector<jchar> wideToUtf16(const std::wstring& w) {
    std::vector<jchar> out;
    out.reserve(w.size());
    for (wchar_t wc : w) {
        uint32_t c = (uint32_t) wc;
        if (c >= 0x10000 && c <= 0x10FFFF) {
            c -= 0x10000;
            out.push_back((jchar) (0xD800 + (c >> 10)));
            out.push_back((jchar) (0xDC00 + (c & 0x3FF)));
        } else if (c < 0x10000) {
            out.push_back((jchar) c);
        } else {
            out.push_back((jchar) 0xFFFD);
        }
    }
    return out;
}

static jstring toJString(JNIEnv* env, const std::wstring& w) {
    std::vector<jchar> u = wideToUtf16(w);
    return env->NewString(u.empty() ? (const jchar*) L"" : u.data(), (jsize) u.size());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_torrentor_MediaInfoNative_inform(JNIEnv* env, jclass, jstring jpath, jboolean complete) {
    const jchar* chars = env->GetStringChars(jpath, nullptr);
    jsize len = env->GetStringLength(jpath);
    std::wstring path = utf16ToWide(chars, len);
    env->ReleaseStringChars(jpath, chars);

    std::wstring report;
    try {
        MediaInfo mi;
        mi.Option(__T("Complete"), complete ? __T("1") : __T("0"));
        if (mi.Open(path) == 0) {
            report = L"";
        } else {
            report = mi.Inform();
            mi.Close();
        }
    } catch (...) {
        report = L"";
    }
    return toJString(env, report);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_torrentor_MediaInfoNative_version(JNIEnv* env, jclass) {
    MediaInfo mi;
    return toJString(env, mi.Option(__T("Info_Version")));
}
