package com.kellen.rag.exception;

/**
 * 上传的文件或填写的信息不能用。
 *
 * <p>提示是写给用户看的，可以原样显示，不带地址或上游响应；别的 {@link IllegalArgumentException} 不保证这一点。表格的提示里会有
 * 工作表名，所以不要写进日志。</p>
 */
public class DocumentRejectedException extends IllegalArgumentException {

    public DocumentRejectedException(String message) {
        super(message);
    }

    public DocumentRejectedException(String message, Throwable cause) {
        super(message, cause);
    }
}
