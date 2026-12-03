package com.asbg.awsstudymcp.qa;


import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import com.asbg.awsstudymcp.idempotency.IdempotencyItem;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Rating;

public interface QaRepository {

	// 새 기록을 저장한다. 같은 키의 항목이 이미 있으면 덮어쓰지 않고 실패한다.
	void save(QaItem record);

	// 새 기록과 멱등성 레코드를 한 번에 저장한다. 저장했으면 빈 값을 돌려준다.
	// 만료되지 않은 같은 키의 레코드가 있으면 아무것도 저장하지 않고 그 레코드를 돌려준다.
	Optional<IdempotencyItem> saveIfKeyUnused(QaItem record, IdempotencyItem idempotency, Instant now);

	Optional<QaItem> find(String userId, String qaId);

	// 한 사용자의 여러 기록을 한 번에 읽는다 (의미 검색 결과 재조회). 없는 qaId는 결과에서 빠지고 순서는 보장하지 않는다.
	// 최대 100개
	List<QaItem> findAll(String userId, Collection<String> qaIds);

	// 최신순으로 limit개까지 읽는다. domain이 null이면 전체, after가 null이면 처음부터
	Page findPage(String userId, Domain domain, Position after, int limit);

	// 최신 평가 갱신과 평가 이력 저장을 한 번에 처리한다.
	// 레코드가 있을 때만 갱신한다. 동시에 삭제된 Q&A가 되살아나지 않아야 한다.
	Optional<QaItem> updateRating(String userId, String qaId, Rating rating, Instant now);

	// 완전 삭제. 대상이 없으면 false
	boolean delete(String userId, String qaId);

	// 목록에서 마지막으로 돌려준 항목의 위치. createdAt은 GSI1 정렬 키 문자열이다.
	record Position(String qaId, String createdAt) {
	}

	// 다음 항목이 없으면 next는 null
	record Page(List<QaItem> items, Position next) {
	}

}
