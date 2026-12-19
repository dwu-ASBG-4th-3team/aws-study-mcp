package com.asbg.awsstudymcp.indexing;

/** 처리 중 QA가 계속 수정·평가돼 같은 실행 안에서 다시 처리하는 횟수를 넘었다. */
class VersionConflictException extends IndexingException {

	VersionConflictException(String message) {
		super(message);
	}

}
