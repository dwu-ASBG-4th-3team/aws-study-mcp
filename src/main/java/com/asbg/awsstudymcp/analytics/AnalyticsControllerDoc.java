package com.asbg.awsstudymcp.analytics;

import com.asbg.awsstudymcp.common.BaseResponse;
import com.asbg.awsstudymcp.qa.enums.Domain;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;

@Tag(name = "Analytics", description = "Cognito Bearer 인증 사용자의 최신 분석 결과")
@ApiResponse(responseCode = "401", description = "인증 필요")
@ApiResponse(responseCode = "500", description = "ANALYTICS_001 접근·설정 오류 / ANALYTICS_002 결과 검증 실패")
@ApiResponse(responseCode = "503", description = "ANALYTICS_003 일시적 오류 재시도 소진")
@ApiResponse(responseCode = "504", description = "ANALYTICS_004 조회 시간 초과")
public interface AnalyticsControllerDoc {
	@Operation(summary = "REST-006 학습 현황 및 약점", description = "미생성은 analysisAvailable=false. 약점과 복습은 각각 최대 5개")
	@ApiResponse(responseCode = "200", description = "정상 또는 미생성", useReturnTypeSchema = true)
	BaseResponse<AnalyticsController.Summary> summary();

	@Operation(summary = "REST-007 반복 질문", description = "도메인별 또는 전체 합산 비율과 저장 순서의 전체 목록")
	@ApiResponse(responseCode = "200", description = "정상 또는 미생성", useReturnTypeSchema = true)
	@ApiResponse(responseCode = "400", description = "COMMON_400 빈 값 또는 잘못된 도메인")
	BaseResponse<AnalyticsController.Repeated> repeated(
			@Parameter(description = "생략 시 전체", schema = @Schema(implementation = Domain.class)) String domain);
}
