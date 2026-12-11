package com.asbg.awsstudymcp.search;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.qa.QaItem;
import com.asbg.awsstudymcp.qa.QaRepository;
import com.asbg.awsstudymcp.qa.enums.Rating;
import com.asbg.awsstudymcp.search.VectorSearchClient.VectorFilter;
import com.asbg.awsstudymcp.search.VectorSearchClient.VectorMatch;
import com.asbg.awsstudymcp.search.VectorSearchClient.VectorSearchException;
import com.asbg.awsstudymcp.search.embedding.EmbeddingException;
import com.asbg.awsstudymcp.search.embedding.EmbeddingProvider;
import com.asbg.awsstudymcp.search.exception.SearchErrorCode;

/**
 * 질문 임베딩 → S3 Vectors 검색(본인 기록만) → DynamoDB 원문 재조회 순서로 찾는다 (docs/search-api.md 7절).
 * 벡터 메타데이터는 비동기로 반영되므로 결과의 소유자·필터 조건은 DynamoDB 값으로 다시 확인한다.
 */
@Service
public class SemanticSearchService implements SearchService {

	private static final Logger log = LoggerFactory.getLogger(SemanticSearchService.class);

	/** 재조회에서 빠지는 결과를 메우려고 topK의 2배까지 가져온다. */
	static final int MAX_CANDIDATES = 20;

	// GEMINI_API_KEY가 없으면 임베딩 빈이 없다. 그래도 서버와 다른 기능은 떠야 하므로 호출 시점에 확인한다.
	private final ObjectProvider<EmbeddingProvider> embeddings;
	private final VectorSearchClient vectors;
	private final QaRepository repository;
	private final double minSimilarity;

	public SemanticSearchService(ObjectProvider<EmbeddingProvider> embeddings, VectorSearchClient vectors,
			QaRepository repository, SearchProperties properties) {
		this.embeddings = embeddings;
		this.vectors = vectors;
		this.repository = repository;
		this.minSimilarity = properties.minSimilarity();
	}

	@Override
	public SearchResult search(String userId, SearchQuery query) {
		if (userId == null || userId.isBlank()) {
			throw new ApiException(CommonErrorCode.UNAUTHORIZED);
		}
		List<Float> vector = embed(query.query());
		int candidates = Math.min(query.topK() * 2, MAX_CANDIDATES);
		List<VectorMatch> matches = queryVectors(vector, candidates,
				new VectorFilter(userId, query.domain(), query.feedback()))
			.stream()
			.filter(m -> m.similarity() >= minSimilarity)
			.toList();
		if (matches.isEmpty()) {
			return SearchResult.empty();
		}

		Map<String, QaItem> found = repository.findAll(userId, matches.stream().map(VectorMatch::qaId).toList())
			.stream()
			.collect(Collectors.toMap(QaItem::getQaId, Function.identity(), (a, b) -> a));
		List<SearchHit> hits = new ArrayList<>();
		for (VectorMatch match : matches) {
			QaItem item = found.get(match.qaId());
			// 없으면 삭제된 QA다. 벡터 삭제는 비동기라 잠시 남을 수 있다.
			if (item == null || !accept(userId, query, item)) {
				continue;
			}
			hits.add(toHit(item));
			if (hits.size() == query.topK()) {
				break;
			}
		}
		return new SearchResult(hits);
	}

	private boolean accept(String userId, SearchQuery query, QaItem item) {
		if (!userId.equals(item.getUserId())) {
			// 본인 PK로만 읽으므로 생기면 안 된다. 생기면 저장 데이터가 잘못된 것이다.
			log.warn("검색 결과의 소유자가 요청자와 다름 qaId={}", item.getQaId());
			return false;
		}
		if (query.domain() != null && query.domain() != item.getDomain()) {
			return false;
		}
		if (query.feedback() != null && query.feedback() != item.getLatestFeedback()) {
			return false;
		}
		return !(query.excludeSuspectedWrong() && item.getLatestFeedback() == Rating.WRONG);
	}

	private static SearchHit toHit(QaItem item) {
		return new SearchHit(item.getQaId(), item.getQuestion(), SearchHit.preview(item.getAnswer()),
				item.getDomain(), item.getTags(), item.getLatestFeedback(), item.getVerification(),
				item.getCreatedAt());
	}

	// 질문 원문은 로그에 남기지 않는다.
	private List<Float> embed(String text) {
		EmbeddingProvider provider = embeddings.getIfAvailable();
		if (provider == null) {
			log.error("임베딩 설정이 없어 검색할 수 없음 (GEMINI_API_KEY 확인)");
			throw new ApiException(CommonErrorCode.INTERNAL_ERROR);
		}
		try {
			return provider.embedQuery(text);
		}
		catch (EmbeddingException e) {
			if (e.isRateLimited()) {
				log.warn("검색 임베딩 호출 한도 초과: {}", e.getMessage());
				throw new ApiException(CommonErrorCode.RATE_LIMITED);
			}
			if (e.isRetryable()) {
				log.warn("검색 임베딩 일시 오류: {}", e.getMessage());
				throw new ApiException(SearchErrorCode.SEARCH_UNAVAILABLE);
			}
			log.error("검색 임베딩 설정 오류: {}", e.getMessage());
			throw new ApiException(CommonErrorCode.INTERNAL_ERROR);
		}
	}

	private List<VectorMatch> queryVectors(List<Float> vector, int topK, VectorFilter filter) {
		try {
			return vectors.query(vector, topK, filter);
		}
		catch (VectorSearchException e) {
			if (e.isRetryable()) {
				log.warn("벡터 검색 일시 오류: {}", e.getMessage());
				throw new ApiException(SearchErrorCode.SEARCH_UNAVAILABLE);
			}
			log.error("벡터 검색 설정 오류: {}", e.getMessage());
			throw new ApiException(CommonErrorCode.INTERNAL_ERROR);
		}
	}

}
