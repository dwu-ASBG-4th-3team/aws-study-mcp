package com.asbg.awsstudymcp.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.qa.DynamoDbQaRepository;
import com.asbg.awsstudymcp.qa.QaItem;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Rating;
import com.asbg.awsstudymcp.qa.enums.Verification;
import com.asbg.awsstudymcp.search.VectorSearchClient.VectorFilter;
import com.asbg.awsstudymcp.search.VectorSearchClient.VectorMatch;
import com.asbg.awsstudymcp.search.VectorSearchClient.VectorSearchException;
import com.asbg.awsstudymcp.search.embedding.EmbeddingException;
import com.asbg.awsstudymcp.search.embedding.EmbeddingProvider;
import com.asbg.awsstudymcp.search.exception.SearchErrorCode;
import com.asbg.awsstudymcp.support.LocalDynamoDb;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient;
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.enhanced.dynamodb.TableSchema;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

class SemanticSearchServiceTest {

	private static final Instant NOW = Instant.parse("2026-12-03T01:00:00Z");
	private static final List<Float> VECTOR = List.of(0.1f, 0.2f);

	private static DynamoDbTable<QaItem> table;
	private static DynamoDbQaRepository repository;

	private final String user = Ulid.next();
	private final List<String> embedded = new ArrayList<>();
	private final List<VectorCall> vectorCalls = new ArrayList<>();

	@BeforeAll
	static void startDynamoDb() {
		DynamoDbClient client = LocalDynamoDb.client();
		DynamoDbEnhancedClient enhanced = DynamoDbEnhancedClient.builder().dynamoDbClient(client).build();
		table = enhanced.table("search-test", TableSchema.fromBean(QaItem.class));
		LocalDynamoDb.createTable(table);
		repository = new DynamoDbQaRepository(enhanced, client, table);
	}

	@Test
	void 유사도_순서대로_DynamoDB_원문을_돌려준다() {
		String first = put(user, Domain.TECH, "S3와 EBS 차이는?", "가".repeat(400), null);
		String second = put(user, Domain.SECURITY, "IAM 역할이란?", "역할은 임시 자격 증명", Rating.CONFUSED);

		SearchResult result = service(matches(second, 0.9, first, 0.8), 0).search(user, SearchQuery.of(" S3 EBS ", 5, null, null));

		assertThat(result.results()).extracting(SearchHit::qaId).containsExactly(second, first);
		SearchHit hit = result.results().get(1);
		assertThat(hit.question()).isEqualTo("S3와 EBS 차이는?");
		assertThat(hit.answerPreview()).hasSize(SearchHit.ANSWER_PREVIEW_LENGTH);
		assertThat(hit.domain()).isEqualTo(Domain.TECH);
		assertThat(hit.verification()).isEqualTo(Verification.UNVERIFIED);
		assertThat(result.results().get(0).latestFeedback()).isEqualTo(Rating.CONFUSED);
		assertThat(embedded).containsExactly("S3 EBS");
	}

	@Test
	void 후보는_topK의_2배_최대_20개이고_필터에_userId를_건다() {
		service(matches(), 0).search(user, SearchQuery.of("q", 3, Domain.TECH, Rating.CONFUSED));
		service(matches(), 0).search(user, SearchQuery.of("q", 10, null, null));

		assertThat(vectorCalls).extracting(VectorCall::topK).containsExactly(6, 20);
		assertThat(vectorCalls.get(0).filter()).isEqualTo(new VectorFilter(user, Domain.TECH, Rating.CONFUSED));
		assertThat(vectorCalls.get(1).filter()).isEqualTo(new VectorFilter(user, null, null));
	}

	@Test
	void 삭제된_QA와_다른_사용자의_QA는_빠진다() {
		String mine = put(user, Domain.TECH, "q", "a", null);
		String others = put(Ulid.next(), Domain.TECH, "q", "a", null);
		String deleted = Ulid.next();

		SearchResult result = service(matches(deleted, 0.99, others, 0.95, mine, 0.9), 0).search(user,
				SearchQuery.of("q", 5, null, null));

		assertThat(result.results()).extracting(SearchHit::qaId).containsExactly(mine);
	}

	@Test
	void 최소_유사도보다_낮으면_버리고_topK개까지만_돌려준다() {
		String a = put(user, Domain.TECH, "q", "a", null);
		String b = put(user, Domain.TECH, "q", "a", null);
		String c = put(user, Domain.TECH, "q", "a", null);

		SearchResult top1 = service(matches(a, 0.9, b, 0.8), 0).search(user, SearchQuery.of("q", 1, null, null));
		SearchResult filtered = service(matches(a, 0.9, b, 0.6, c, 0.4), 0.55).search(user,
				SearchQuery.of("q", 5, null, null));

		assertThat(top1.results()).extracting(SearchHit::qaId).containsExactly(a);
		assertThat(filtered.results()).extracting(SearchHit::qaId).containsExactly(a, b);
	}

	@Test
	void 결과가_없으면_빈_목록() {
		assertThat(service(matches(), 0).search(user, SearchQuery.of("q", 5, null, null)).results()).isEmpty();
	}

	@Test
	void 오류_의심_QA는_일반_검색에는_나오고_ask_study에서는_빠진다() {
		String wrong = put(user, Domain.TECH, "q", "a", Rating.WRONG);
		String ok = put(user, Domain.TECH, "q", "a", Rating.UNDERSTOOD);
		SearchQuery query = SearchQuery.of("q", 5, null, null);

		assertThat(service(matches(wrong, 0.9, ok, 0.8), 0).search(user, query).results())
			.extracting(SearchHit::qaId)
			.containsExactly(wrong, ok);
		assertThat(service(matches(wrong, 0.9, ok, 0.8), 0).search(user, query.excludingSuspectedWrong()).results())
			.extracting(SearchHit::qaId)
			.containsExactly(ok);
	}

	// 피드백·도메인이 바뀐 뒤 벡터 메타데이터가 아직 반영되지 않은 경우
	@Test
	void 필터_조건은_DynamoDB_값으로_다시_확인한다() {
		String changedFeedback = put(user, Domain.TECH, "q", "a", Rating.UNDERSTOOD);
		String changedDomain = put(user, Domain.BILLING, "q", "a", Rating.CONFUSED);
		String match = put(user, Domain.TECH, "q", "a", Rating.CONFUSED);

		SearchResult result = service(matches(changedFeedback, 0.9, changedDomain, 0.85, match, 0.8), 0).search(user,
				SearchQuery.of("q", 5, Domain.TECH, Rating.CONFUSED));

		assertThat(result.results()).extracting(SearchHit::qaId).containsExactly(match);
	}

	@Test
	void 임베딩_오류를_검색_오류_코드로_바꾼다() {
		assertThat(embeddingFailure(new EmbeddingException("429", true, true, null)))
			.isEqualTo(CommonErrorCode.RATE_LIMITED);
		assertThat(embeddingFailure(new EmbeddingException("503", true)))
			.isEqualTo(SearchErrorCode.SEARCH_UNAVAILABLE);
		assertThat(embeddingFailure(new EmbeddingException("401", false)))
			.isEqualTo(CommonErrorCode.INTERNAL_ERROR);
	}

	@Test
	void 벡터_검색_오류를_검색_오류_코드로_바꾼다() {
		assertThat(vectorFailure(new VectorSearchException("throttled", true, null)))
			.isEqualTo(SearchErrorCode.SEARCH_UNAVAILABLE);
		assertThat(vectorFailure(new VectorSearchException("access denied", false, null)))
			.isEqualTo(CommonErrorCode.INTERNAL_ERROR);
	}

	@Test
	void 임베딩_설정이_없으면_내부_오류() {
		var service = new SemanticSearchService(new StaticListableBeanFactory().getBeanProvider(EmbeddingProvider.class),
				(v, k, f) -> List.of(), repository, properties(0));

		assertThatThrownBy(() -> service.search(user, SearchQuery.of("q", 5, null, null)))
			.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(CommonErrorCode.INTERNAL_ERROR));
	}

	private Object embeddingFailure(EmbeddingException error) {
		EmbeddingProvider failing = new FakeEmbedding() {
			@Override
			public List<Float> embedQuery(String query) {
				throw error;
			}
		};
		var service = new SemanticSearchService(provider(failing), (v, k, f) -> List.of(), repository, properties(0));
		return codeOf(() -> service.search(user, SearchQuery.of("q", 5, null, null)));
	}

	private Object vectorFailure(VectorSearchException error) {
		var service = new SemanticSearchService(provider(new FakeEmbedding()), (v, k, f) -> {
			throw error;
		}, repository, properties(0));
		return codeOf(() -> service.search(user, SearchQuery.of("q", 5, null, null)));
	}

	private static Object codeOf(Runnable call) {
		try {
			call.run();
		}
		catch (ApiException e) {
			return e.code();
		}
		throw new AssertionError("ApiException이 나지 않음");
	}

	private SemanticSearchService service(List<VectorMatch> result, double minSimilarity) {
		VectorSearchClient vectors = (vector, topK, filter) -> {
			vectorCalls.add(new VectorCall(vector, topK, filter));
			return result;
		};
		return new SemanticSearchService(provider(new FakeEmbedding()), vectors, repository, properties(minSimilarity));
	}

	private org.springframework.beans.factory.ObjectProvider<EmbeddingProvider> provider(EmbeddingProvider p) {
		return new StaticListableBeanFactory(Map.of("embedding", p)).getBeanProvider(EmbeddingProvider.class);
	}

	private static SearchProperties properties(double minSimilarity) {
		return new SearchProperties("bucket", "index", minSimilarity);
	}

	private static List<VectorMatch> matches(Object... idAndSimilarity) {
		List<VectorMatch> list = new ArrayList<>();
		for (int i = 0; i < idAndSimilarity.length; i += 2) {
			list.add(new VectorMatch((String) idAndSimilarity[i], (Double) idAndSimilarity[i + 1]));
		}
		return list;
	}

	private static String put(String userId, Domain domain, String question, String answer, Rating feedback) {
		String qaId = Ulid.next();
		QaItem item = QaItem.create(userId, qaId, domain, NOW);
		item.setQuestion(question);
		item.setAnswer(answer);
		item.setVerification(Verification.UNVERIFIED);
		item.setLatestFeedback(feedback);
		table.putItem(item);
		return qaId;
	}

	private record VectorCall(List<Float> vector, int topK, VectorFilter filter) {
	}

	private class FakeEmbedding implements EmbeddingProvider {

		@Override
		public List<Float> embedQuery(String query) {
			embedded.add(query);
			return VECTOR;
		}

		@Override
		public List<Float> embedDocument(String title, String text) {
			throw new UnsupportedOperationException();
		}

		@Override
		public String modelId() {
			return "test-model";
		}

		@Override
		public int dimension() {
			return VECTOR.size();
		}

	}

}
