package com.asbg.awsstudymcp.indexing;

/** 메시지를 실패로 돌려 SQS가 다시 전달하게 한다. 원문·키 등 민감한 값은 메시지에 넣지 않는다. */
class IndexingException extends RuntimeException {

	IndexingException(String message) {
		super(message);
	}

	IndexingException(String message, Throwable cause) {
		super(message, cause);
	}

}
