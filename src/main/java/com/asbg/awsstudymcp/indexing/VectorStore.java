package com.asbg.awsstudymcp.indexing;

import java.util.List;
import java.util.Optional;

/** 인덱싱 Lambda가 쓰는 벡터 저장소. 키는 qaId이고 같은 키로 저장하면 통째로 덮어쓴다. */
interface VectorStore {

	/** 저장된 벡터 값. 없으면 빈 값 */
	Optional<List<Float>> find(String qaId);

	/** 메타데이터는 매번 전체를 넣는다 (docs/search-api.md 9절). */
	void put(String qaId, List<Float> vector, QaSnapshot qa);

	/** 없는 키를 지워도 성공한다. */
	void delete(String qaId);

}
