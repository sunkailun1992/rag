package com.kellen.rag.exception;

/**
 * 上传的文件或填写的信息不能用。
 *
 * <p>提示是写给用户看的固定文字，不带文件内容、地址或上游响应，可以原样显示；别的 {@link IllegalArgumentException} 不保证这一点。</p>
 */
public class DocumentRejectedException extends IllegalArgumentException {

    public DocumentRejectedException(String message) {
        super(message);
    }

    public DocumentRejectedException(String message, Throwable cause) {
        super(message, cause);
    }
}
