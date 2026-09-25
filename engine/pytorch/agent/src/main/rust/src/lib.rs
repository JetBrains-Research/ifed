use std::panic::{catch_unwind, AssertUnwindSafe};
use std::{ptr, slice, str};
use tokenizers::Tokenizer;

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
    len: usize,
}

impl Default for Encoding {
    fn default() -> Self {
        Self {
            ids: ptr::null_mut(),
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
    out: *mut *mut Tokenizer,
) -> Status {
    boundary(|| {
        let out = out.as_mut().ok_or(Status::InvalidArgument)?;
        *out = ptr::null_mut();
        let tokenizer = Tokenizer::from_bytes(text(data, len)?.as_bytes())
            .map_err(|_| Status::InvalidConfig)?;
        *out = Box::into_raw(Box::new(tokenizer));
        Ok(())
    })
}

#[no_mangle]
unsafe extern "C" fn ifed_tokenizer_free(handle: *mut Tokenizer) {
    boundary(|| {
        if !handle.is_null() {
            drop(Box::from_raw(handle));
        }
        Ok(())
    });
}

#[no_mangle]
unsafe extern "C" fn ifed_tokenizer_vocab_size(
    handle: *const Tokenizer,
    out: *mut usize,
) -> Status {
    boundary(|| {
        let out = out.as_mut().ok_or(Status::InvalidArgument)?;
        *out = 0;
        *out = handle
            .as_ref()
            .ok_or(Status::InvalidArgument)?
            .get_vocab_size(true);
        Ok(())
    })
}

#[no_mangle]
unsafe extern "C" fn ifed_tokenizer_token_to_id(
    handle: *const Tokenizer,
    data: *const u8,
    len: usize,
    out: *mut i64,
) -> Status {
    boundary(|| {
        let out = out.as_mut().ok_or(Status::InvalidArgument)?;
        *out = -1;
        let tokenizer = handle.as_ref().ok_or(Status::InvalidArgument)?;
        *out = tokenizer
            .token_to_id(text(data, len)?)
            .map(i64::from)
            .unwrap_or(-1);
        Ok(())
    })
}

#[no_mangle]
unsafe extern "C" fn ifed_tokenizer_encode(
    handle: *const Tokenizer,
    data: *const u8,
    len: usize,
    add_special_tokens: bool,
    out: *mut Encoding,
) -> Status {
    boundary(|| {
        let out = out.as_mut().ok_or(Status::InvalidArgument)?;
        *out = Encoding::default();
        let tokenizer = handle.as_ref().ok_or(Status::InvalidArgument)?;
        let encoded = tokenizer
            .encode(text(data, len)?, add_special_tokens)
            .map_err(|_| Status::EncodeFailed)?;
        let ids = encoded.get_ids().to_vec().into_boxed_slice();
        if !ids.is_empty() {
            out.len = ids.len();
            out.ids = Box::into_raw(ids) as *mut u32;
        }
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
        }
        Ok(())
    });
}

#[cfg(test)]
mod tests;
