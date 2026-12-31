#pragma once
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// One serial owner per connection. Pointers are borrowed until the next operation.
typedef struct ZLCamera ZLCamera;
ZLCamera*               zl_create(void);
// Opt in before connecting. Reconnect only to the same non-empty device identity.
void zl_set_recovery(ZLCamera* c, int enabled);
// Enable only for a user-confirmed direct hotspot. Check the vendor before listing cards.
void zl_require_nikon(ZLCamera* c, int enabled);
int zl_reconnects(ZLCamera* c);
// Diagnostics contain only numeric operation, response, category and retry counts.
const char* zl_report(ZLCamera* c);
int zl_identified(ZLCamera* c);
int zl_connected(ZLCamera* c);
int zl_pending(ZLCamera* c);
void                    zl_destroy(ZLCamera* c);
int                     zl_connect(ZLCamera* c, const char* ip, uint16_t port, const uint8_t* guid);
const char*             zl_error(ZLCamera* c);
const char*             zl_model(ZLCamera* c);
int                     zl_refresh(ZLCamera* c);
uint32_t                zl_handle(ZLCamera* c, int index);
int                     zl_info(ZLCamera* c, uint32_t id);
const char*             zl_name(ZLCamera* c);
const char*             zl_key(ZLCamera* c);
int                     zl_thumb(ZLCamera* c, uint32_t id);
const uint8_t*          zl_bytes(ZLCamera* c);
// Synchronous, borrowed for this download. First position excludes the prefix check.
typedef void (*ZLProgress)(void* context, uint32_t position, uint32_t total);
int zl_download_progress(ZLCamera* c, uint32_t id, const char* expectedKey, const char* path,
                         ZLProgress callback, void* context);
// path is a caller-owned per-photo partial file. Success requires all bytes.
int zl_download(ZLCamera* c, uint32_t id, const char* expectedKey, const char* path);
#ifdef __cplusplus
}
#endif
