from pathlib import Path
import sys


def replace_once(path: Path, old: str, new: str) -> None:
    text = path.read_text(encoding="utf-8")
    if text.count(old) != 1:
        raise SystemExit(f"expected one patch anchor in {path}: {old[:80]!r}")
    path.write_text(text.replace(old, new, 1), encoding="utf-8")


root = Path(sys.argv[1])
mapped_c = root / "src" / "hev-mapped-dns.c"
mapped_h = root / "src" / "hev-mapped-dns.h"
tunnel_c = root / "src" / "hev-socks5-tunnel.c"
jni_c = root / "src" / "hev-jni.c"

replace_once(
    mapped_c,
    "#include <string.h>\n",
    "#include <string.h>\n#include <pthread.h>\n",
)
replace_once(
    mapped_c,
    "static HevMappedDNS *singleton;\n",
    "static HevMappedDNS *singleton;\n"
    "static pthread_mutex_t mapped_dns_mutex = PTHREAD_MUTEX_INITIALIZER;\n",
)
replace_once(
    mapped_c,
    "HevMappedDNS *\n"
    "hev_mapped_dns_get (void)\n"
    "{\n"
    "    return singleton;\n"
    "}",
    "HevMappedDNS *\n"
    "hev_mapped_dns_get (void)\n"
    "{\n"
    "    HevMappedDNS *self;\n"
    "    pthread_mutex_lock (&mapped_dns_mutex);\n"
    "    self = singleton;\n"
    "    pthread_mutex_unlock (&mapped_dns_mutex);\n"
    "    return self;\n"
    "}",
)
replace_once(
    mapped_c,
    "hev_mapped_dns_put (HevMappedDNS *self)\n"
    "{\n"
    "    singleton = self;\n"
    "}",
    "hev_mapped_dns_put (HevMappedDNS *self)\n"
    "{\n"
    "    pthread_mutex_lock (&mapped_dns_mutex);\n"
    "    singleton = self;\n"
    "    pthread_mutex_unlock (&mapped_dns_mutex);\n"
    "}",
)
replace_once(
    mapped_c,
    "int\n"
    "hev_mapped_dns_handle (HevMappedDNS *self, void *req, int qlen, void *res,\n"
    "                       int slen)",
    "static int\n"
    "hev_mapped_dns_handle_unlocked (HevMappedDNS *self, void *req, int qlen,\n"
    "                                void *res, int slen)",
)
replace_once(
    mapped_c,
    "    return off;\n"
    "}\n\n"
    "const char *\n"
    "hev_mapped_dns_lookup (HevMappedDNS *self, int ip)",
    "    return off;\n"
    "}\n\n"
    "int\n"
    "hev_mapped_dns_handle (HevMappedDNS *self, void *req, int qlen, void *res,\n"
    "                       int slen)\n"
    "{\n"
    "    int result;\n"
    "    pthread_mutex_lock (&mapped_dns_mutex);\n"
    "    result = hev_mapped_dns_handle_unlocked (self, req, qlen, res, slen);\n"
    "    pthread_mutex_unlock (&mapped_dns_mutex);\n"
    "    return result;\n"
    "}\n\n"
    "static const char *\n"
    "hev_mapped_dns_lookup_unlocked (HevMappedDNS *self, int ip)",
)
replace_once(
    mapped_c,
    "    return node->name;\n"
    "}\n\n"
    "int\n"
    "hev_mapped_dns_construct (HevMappedDNS *self, int net, int mask, int max)",
    "    return node->name;\n"
    "}\n\n"
    "const char *\n"
    "hev_mapped_dns_lookup (HevMappedDNS *self, int ip)\n"
    "{\n"
    "    const char *name;\n"
    "    pthread_mutex_lock (&mapped_dns_mutex);\n"
    "    name = hev_mapped_dns_lookup_unlocked (self, ip);\n"
    "    pthread_mutex_unlock (&mapped_dns_mutex);\n"
    "    return name;\n"
    "}\n\n"
    "char *\n"
    "hev_mapped_dns_lookup_copy (int ip)\n"
    "{\n"
    "    HevMappedDNS *self;\n"
    "    const char *name;\n"
    "    char *copy = NULL;\n\n"
    "    pthread_mutex_lock (&mapped_dns_mutex);\n"
    "    self = singleton;\n"
    "    if (self) {\n"
    "        name = hev_mapped_dns_lookup_unlocked (self, ip);\n"
    "        if (name)\n"
    "            copy = strdup (name);\n"
    "    }\n"
    "    pthread_mutex_unlock (&mapped_dns_mutex);\n"
    "    return copy;\n"
    "}\n\n"
    "int\n"
    "hev_mapped_dns_construct (HevMappedDNS *self, int net, int mask, int max)",
)
replace_once(
    mapped_h,
    "const char *hev_mapped_dns_lookup (HevMappedDNS *self, int ip);\n",
    "const char *hev_mapped_dns_lookup (HevMappedDNS *self, int ip);\n"
    "char *hev_mapped_dns_lookup_copy (int ip);\n",
)
replace_once(
    tunnel_c,
    "    if (dns) {\n"
    "        hev_object_unref (HEV_OBJECT (dns));\n"
    "        hev_mapped_dns_put (NULL);\n"
    "    }\n",
    "    if (dns) {\n"
    "        hev_mapped_dns_put (NULL);\n"
    "        hev_object_unref (HEV_OBJECT (dns));\n"
    "    }\n",
)
replace_once(
    jni_c,
    "#include <stdatomic.h>\n",
    "#include <stdatomic.h>\n#include <arpa/inet.h>\n#include <stdlib.h>\n",
)
replace_once(
    jni_c,
    '#include "hev-main.h"\n',
    '#include "hev-main.h"\n#include "hev-mapped-dns.h"\n',
)
replace_once(
    jni_c,
    "static jlongArray native_get_stats (JNIEnv *env, jobject thiz);\n",
    "static jlongArray native_get_stats (JNIEnv *env, jobject thiz);\n"
    "static jstring native_lookup_mapped_dns (JNIEnv *env, jobject thiz,\n"
    "                                         jstring ip);\n",
)
replace_once(
    jni_c,
    '    { "TProxyGetStats", "()[J", (void *)native_get_stats },\n',
    '    { "TProxyGetStats", "()[J", (void *)native_get_stats },\n'
    '    { "TProxyLookupMappedDNS", "(Ljava/lang/String;)Ljava/lang/String;",\n'
    "      (void *)native_lookup_mapped_dns },\n",
)
replace_once(
    jni_c,
    "#endif /* ANDROID */",
    "static jstring\n"
    "native_lookup_mapped_dns (JNIEnv *env, jobject thiz, jstring ip)\n"
    "{\n"
    "    const char *text;\n"
    "    struct in_addr addr;\n"
    "    char *name;\n"
    "    jstring result = NULL;\n\n"
    "    if (!ip)\n"
    "        return NULL;\n"
    "    text = (*env)->GetStringUTFChars (env, ip, NULL);\n"
    "    if (!text)\n"
    "        return NULL;\n"
    "    if (inet_aton (text, &addr)) {\n"
    "        name = hev_mapped_dns_lookup_copy ((int)addr.s_addr);\n"
    "        if (name) {\n"
    "            result = (*env)->NewStringUTF (env, name);\n"
    "            free (name);\n"
    "        }\n"
    "    }\n"
    "    (*env)->ReleaseStringUTFChars (env, ip, text);\n"
    "    return result;\n"
    "}\n\n"
    "#endif /* ANDROID */",
)
