use std::panic::{catch_unwind, AssertUnwindSafe};
use std::{ptr, slice, str};
use tokenizers::{PaddingParams, PaddingStrategy, PostProcessor, Tokenizer, TruncationParams};

struct IfedTokenizer {
    tokenizer: Tokenizer,
    max_len: usize,
    special_tokens: usize,
}

impl IfedTokenizer {
    fn new(mut tokenizer: Tokenizer, max_len: usize) -> Result<Self, Status> {
        if !(1..=65536).contains(&max_len) {
            return Err(Status::InvalidConfig);
        }
        let mut padding = match tokenizer.get_padding() {
            Some(padding) => padding.clone(),
            None => PaddingParams {
                pad_id: tokenizer
                    .token_to_id("[PAD]")
                    .ok_or(Status::InvalidConfig)?,
                ..PaddingParams::default()
            },
        };
        padding.strategy = PaddingStrategy::Fixed(max_len);
        padding.pad_to_multiple_of = None;
        tokenizer.with_padding(Some(padding));
        let truncation = TruncationParams {
            max_length: max_len,
            direction: tokenizer
                .get_truncation()
                .map(|t| t.direction)
                .unwrap_or_default(),
            ..TruncationParams::default()
        };
        let processor = tokenizer.get_post_processor().cloned();
        let special_tokens = processor.as_ref().map_or(0, |p| p.added_tokens(false));
        // Upstream's setter assumes special tokens are enabled; we validate that budget per encode.
        tokenizer.with_post_processor(None::<tokenizers::processors::PostProcessorWrapper>);
        tokenizer
            .with_truncation(Some(truncation))
            .map_err(|_| Status::InvalidConfig)?;
        tokenizer.with_post_processor(processor);
        Ok(Self {
            tokenizer,
            max_len,
            special_tokens,
        })
    }
}

#[repr(i32)]
#[derive(Debug, PartialEq)]
enum Status {
    Ok = 0,
    InvalidArgument = 1,
    InvalidUtf8 = 2,
    InvalidConfig = 3,
    EncodeFailed = 4,
    InternalError = 5,
}

#[repr(C)]
struct Encoding {
    ids: *mut u32,
    attention_mask: *mut u32,
    len: usize,
}

impl Default for Encoding {
    fn default() -> Self {
        Self {
            ids: ptr::null_mut(),
            attention_mask: ptr::null_mut(),
            len: 0,
        }
    }
}

fn boundary(f: impl FnOnce() -> Result<(), Status>) -> Status {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(Ok(())) => Status::Ok,
        Ok(Err(status)) => status,
        Err(_) => Status::InternalError,
    }
}

unsafe fn text<'a>(data: *const u8, len: usize) -> Result<&'a str, Status> {
    if len == 0 {
        return Ok("");
    }
    if data.is_null() || len > isize::MAX as usize {
        return Err(Status::InvalidArgument);
    }
    str::from_utf8(slice::from_raw_parts(data, len)).map_err(|_| Status::InvalidUtf8)
}

#[no_mangle]
unsafe extern "C" fn ifed_tokenizer_create(
    data: *const u8,
    len: usize,
    max_len: usize,
    out: *mut *mut IfedTokenizer,
) -> Status {
    boundary(|| {
        let out = out.as_mut().ok_or(Status::InvalidArgument)?;
        *out = ptr::null_mut();
        let tokenizer = Tokenizer::from_bytes(text(data, len)?.as_bytes())
            .map_err(|_| Status::InvalidConfig)?;
        *out = Box::into_raw(Box::new(IfedTokenizer::new(tokenizer, max_len)?));
        Ok(())
    })
}

#[no_mangle]
unsafe extern "C" fn ifed_tokenizer_free(handle: *mut IfedTokenizer) {
    boundary(|| {
        if !handle.is_null() {
            drop(Box::from_raw(handle));
        }
        Ok(())
    });
}

#[no_mangle]
unsafe extern "C" fn ifed_tokenizer_vocab_size(
    handle: *const IfedTokenizer,
    out: *mut usize,
) -> Status {
    boundary(|| {
        let out = out.as_mut().ok_or(Status::InvalidArgument)?;
        *out = 0;
        *out = handle
            .as_ref()
            .ok_or(Status::InvalidArgument)?
            .tokenizer
            .get_vocab_size(true);
        Ok(())
    })
}

#[no_mangle]
unsafe extern "C" fn ifed_tokenizer_token_to_id(
    handle: *const IfedTokenizer,
    data: *const u8,
    len: usize,
    out: *mut i64,
) -> Status {
    boundary(|| {
        let out = out.as_mut().ok_or(Status::InvalidArgument)?;
        *out = -1;
        let tokenizer = handle.as_ref().ok_or(Status::InvalidArgument)?;
        *out = tokenizer
            .tokenizer
            .token_to_id(text(data, len)?)
            .map(i64::from)
            .unwrap_or(-1);
        Ok(())
    })
}

#[no_mangle]
unsafe extern "C" fn ifed_tokenizer_pad_id(handle: *const IfedTokenizer, out: *mut i64) -> Status {
    boundary(|| {
        let out = out.as_mut().ok_or(Status::InvalidArgument)?;
        *out = -1;
        let handle = handle.as_ref().ok_or(Status::InvalidArgument)?;
        *out = i64::from(
            handle
                .tokenizer
                .get_padding()
                .ok_or(Status::InvalidConfig)?
                .pad_id,
        );
        Ok(())
    })
}

#[no_mangle]
unsafe extern "C" fn ifed_tokenizer_encode(
    handle: *const IfedTokenizer,
    data: *const u8,
    len: usize,
    add_special_tokens: bool,
    out: *mut Encoding,
) -> Status {
    boundary(|| {
        let out = out.as_mut().ok_or(Status::InvalidArgument)?;
        *out = Encoding::default();
        let handle = handle.as_ref().ok_or(Status::InvalidArgument)?;
        if add_special_tokens && handle.max_len < handle.special_tokens {
            return Err(Status::InvalidConfig);
        }
        let encoded = handle
            .tokenizer
            .encode(text(data, len)?, add_special_tokens)
            .map_err(|_| Status::EncodeFailed)?;
        if encoded.get_ids().len() != handle.max_len
            || encoded.get_attention_mask().len() != handle.max_len
        {
            return Err(Status::InternalError);
        }
        let ids = encoded.get_ids().to_vec().into_boxed_slice();
        let attention_mask = encoded.get_attention_mask().to_vec().into_boxed_slice();
        out.len = ids.len();
        out.ids = Box::into_raw(ids) as *mut u32;
        out.attention_mask = Box::into_raw(attention_mask) as *mut u32;
        Ok(())
    })
}

#[no_mangle]
unsafe extern "C" fn ifed_tokenizer_encoding_free(encoding: *mut Encoding) {
    boundary(|| {
        if let Some(out) = encoding.as_mut() {
            let owned = std::mem::take(out);
            if !owned.ids.is_null() {
                drop(Box::from_raw(ptr::slice_from_raw_parts_mut(
                    owned.ids, owned.len,
                )));
            }
            if !owned.attention_mask.is_null() {
                drop(Box::from_raw(ptr::slice_from_raw_parts_mut(
                    owned.attention_mask,
                    owned.len,
                )));
            }
        }
        Ok(())
    });
}

#[cfg(test)]
mod tests;
