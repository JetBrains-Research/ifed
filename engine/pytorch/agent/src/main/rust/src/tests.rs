use super::*;

const CONFIG: &[u8] = br#"{"version":"1.0","model":{"type":"WordLevel","vocab":{"[UNK]":0,"[PAD]":1,"hello":2},"unk_token":"[UNK]"}}"#;

struct Handle(*mut IfedTokenizer);

impl Handle {
    fn new(config: &[u8]) -> Self {
        let mut handle = ptr::null_mut();
        assert_eq!(
            unsafe { ifed_tokenizer_create(config.as_ptr(), config.len(), 4, &mut handle) },
            Status::Ok
        );
        Self(handle)
    }
}

impl Drop for Handle {
    fn drop(&mut self) {
        unsafe { ifed_tokenizer_free(self.0) };
    }
}

#[test]
fn invalid_config_and_utf8_leave_no_handle() {
    for (input, status) in [
        (b"not json".as_slice(), Status::InvalidConfig),
        (b"{}".as_slice(), Status::InvalidConfig),
        (b"\xff".as_slice(), Status::InvalidUtf8),
    ] {
        let mut handle = ptr::null_mut();
        assert_eq!(
            unsafe { ifed_tokenizer_create(input.as_ptr(), input.len(), 4, &mut handle) },
            status
        );
        assert!(handle.is_null());
    }
    let _valid = Handle::new(CONFIG);
}

#[test]
fn encoding_and_lookup_recover_after_invalid_utf8() {
    let handle = Handle::new(CONFIG);
    let mut encoded = Encoding::default();
    let mut id = 123;
    unsafe {
        assert_eq!(
            ifed_tokenizer_encode(handle.0, b"\xff".as_ptr(), 1, false, &mut encoded),
            Status::InvalidUtf8
        );
        assert!(encoded.ids.is_null());
        assert!(encoded.attention_mask.is_null());
        assert_eq!(encoded.len, 0);
        assert_eq!(
            ifed_tokenizer_token_to_id(handle.0, b"\xff".as_ptr(), 1, &mut id),
            Status::InvalidUtf8
        );
        assert_eq!(id, -1);
        assert_eq!(
            ifed_tokenizer_encode(handle.0, b"hello".as_ptr(), 5, false, &mut encoded),
            Status::Ok
        );
        assert_eq!(
            slice::from_raw_parts(encoded.ids, encoded.len),
            &[2, 1, 1, 1]
        );
        assert_eq!(
            slice::from_raw_parts(encoded.attention_mask, encoded.len),
            &[1, 0, 0, 0]
        );
        ifed_tokenizer_encoding_free(&mut encoded);
        ifed_tokenizer_encoding_free(&mut encoded);
        assert!(encoded.ids.is_null());
        assert!(encoded.attention_mask.is_null());
        assert_eq!(encoded.len, 0);
        assert_eq!(
            ifed_tokenizer_encode(handle.0, ptr::null(), 0, false, &mut encoded),
            Status::Ok
        );
        assert_eq!(
            slice::from_raw_parts(encoded.ids, encoded.len),
            &[1, 1, 1, 1]
        );
        assert_eq!(
            slice::from_raw_parts(encoded.attention_mask, encoded.len),
            &[0, 0, 0, 0]
        );
        ifed_tokenizer_encoding_free(&mut encoded);
        let mut pad = -1;
        assert_eq!(ifed_tokenizer_pad_id(handle.0, &mut pad), Status::Ok);
        assert_eq!(pad, 1);
        let mut size = 0;
        assert_eq!(ifed_tokenizer_vocab_size(handle.0, &mut size), Status::Ok);
        assert_eq!(size, 3);
        assert_eq!(
            ifed_tokenizer_token_to_id(handle.0, b"hello".as_ptr(), 5, &mut id),
            Status::Ok
        );
        assert_eq!(id, 2);
        assert_eq!(
            ifed_tokenizer_token_to_id(handle.0, b"missing".as_ptr(), 7, &mut id),
            Status::Ok
        );
        assert_eq!(id, -1);
    }
}

#[test]
fn encoding_error_returns_status_and_preserves_handle() {
    let config =
        br#"{"model":{"type":"WordLevel","vocab":{"[PAD]":1,"hello":2},"unk_token":"missing"}}"#;
    let handle = Handle::new(config);
    let mut encoded = Encoding::default();
    unsafe {
        assert_eq!(
            ifed_tokenizer_encode(handle.0, b"private input".as_ptr(), 13, false, &mut encoded),
            Status::EncodeFailed
        );
        assert!(encoded.ids.is_null());
        assert!(encoded.attention_mask.is_null());
        ifed_tokenizer_encoding_free(&mut encoded);
        assert_eq!(
            ifed_tokenizer_encode(handle.0, b"hello".as_ptr(), 5, false, &mut encoded),
            Status::Ok
        );
        assert_eq!(
            slice::from_raw_parts(encoded.ids, encoded.len),
            &[2, 1, 1, 1]
        );
        assert_eq!(
            slice::from_raw_parts(encoded.attention_mask, encoded.len),
            &[1, 0, 0, 0]
        );
        ifed_tokenizer_encoding_free(&mut encoded);
    }
}

#[test]
fn invalid_ffi_arguments_return_status() {
    let mut handle = ptr::null_mut();
    let mut encoded = Encoding::default();
    let mut size = 99;
    unsafe {
        assert_eq!(
            ifed_tokenizer_create(CONFIG.as_ptr(), CONFIG.len(), 4, ptr::null_mut()),
            Status::InvalidArgument
        );
        assert_eq!(
            ifed_tokenizer_create(ptr::null(), 1, 4, &mut handle),
            Status::InvalidArgument
        );
        assert_eq!(
            ifed_tokenizer_create(CONFIG.as_ptr(), usize::MAX, 4, &mut handle),
            Status::InvalidArgument
        );
        assert_eq!(
            ifed_tokenizer_encode(ptr::null(), ptr::null(), 0, false, &mut encoded),
            Status::InvalidArgument
        );
        assert_eq!(
            ifed_tokenizer_vocab_size(ptr::null(), &mut size),
            Status::InvalidArgument
        );
        assert_eq!(size, 0);
        ifed_tokenizer_free(ptr::null_mut());
        ifed_tokenizer_encoding_free(ptr::null_mut());
    }
}

#[test]
fn unwinding_panic_stays_inside_boundary() {
    assert_eq!(boundary(|| panic!("test panic")), Status::InternalError);
    assert_eq!(boundary(|| Ok(())), Status::Ok);
}

#[test]
fn invalid_output_width_leaves_no_handle() {
    for max_len in [0, 65537, usize::MAX] {
        let mut handle = ptr::null_mut();
        assert_eq!(
            unsafe { ifed_tokenizer_create(CONFIG.as_ptr(), CONFIG.len(), max_len, &mut handle) },
            Status::InvalidConfig
        );
        assert!(handle.is_null());
    }
}
