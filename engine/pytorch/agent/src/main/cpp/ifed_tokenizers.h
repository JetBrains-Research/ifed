#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct IfedTokenizer IfedTokenizer;

typedef enum {
    IFED_TOKENIZER_OK = 0,
    IFED_TOKENIZER_INVALID_ARGUMENT = 1,
    IFED_TOKENIZER_INVALID_UTF8 = 2,
    IFED_TOKENIZER_INVALID_CONFIG = 3,
    IFED_TOKENIZER_ENCODE_FAILED = 4,
    IFED_TOKENIZER_INTERNAL_ERROR = 5,
} IfedTokenizerStatus;

typedef struct {
    uint32_t* ids;
    uint32_t* attention_mask;
    size_t len;
} IfedTokenizerEncoding;

// Buffers are borrowed for each call; successful handles and encodings require their matching free.
IfedTokenizerStatus ifed_tokenizer_create(const char* data, size_t len, size_t max_len, IfedTokenizer** out);
void ifed_tokenizer_free(IfedTokenizer* handle);
IfedTokenizerStatus ifed_tokenizer_vocab_size(const IfedTokenizer* handle, size_t* out);
IfedTokenizerStatus ifed_tokenizer_pad_id(const IfedTokenizer* handle, int64_t* out);
IfedTokenizerStatus ifed_tokenizer_token_to_id(const IfedTokenizer* handle, const char* data, size_t len, int64_t* out);
IfedTokenizerStatus ifed_tokenizer_encode(const IfedTokenizer* handle, const char* data, size_t len, bool add_special_tokens, IfedTokenizerEncoding* out);
void ifed_tokenizer_encoding_free(IfedTokenizerEncoding* encoding);

#ifdef __cplusplus
}
#endif
