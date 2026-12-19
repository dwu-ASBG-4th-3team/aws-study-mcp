package com.asbg.awsstudymcp.indexing;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/** 메모리 벡터 저장소. 저장할 때 받은 QA 값을 메타데이터로 기억한다. */
final class FakeVectorStore implements VectorStore {

	final Map<String, List<Float>> stored = new HashMap<>();
	final Map<String, QaSnapshot> metadata = new HashMap<>();
	int puts;
	Runnable onPut;
	RuntimeException failure;

	@Override
	public Optional<List<Float>> find(String qaId) {
		return Optional.ofNullable(stored.get(qaId));
	}

	@Override
	public void put(String qaId, List<Float> vector, QaSnapshot qa) {
		if (failure != null) {
			throw failure;
		}
		puts++;
		stored.put(qaId, vector);
		metadata.put(qaId, qa);
		if (onPut != null) {
			onPut.run();
		}
	}

	@Override
	public void delete(String qaId) {
		stored.remove(qaId);
		metadata.remove(qaId);
	}

	@Override
	public void forEach(Consumer<VectorInfo> consumer) {
		List.copyOf(stored.keySet()).forEach(qaId -> {
			QaSnapshot qa = metadata.get(qaId);
			consumer.accept(new VectorInfo(qaId, qa == null ? null : qa.userId(), qa == null ? null : qa.version()));
		});
	}

}
