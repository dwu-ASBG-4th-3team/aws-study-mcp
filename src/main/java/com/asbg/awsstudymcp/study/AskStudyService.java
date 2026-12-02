package com.asbg.awsstudymcp.study;

import java.util.List;

import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Verification;

public interface AskStudyService {

	/**
	 * Generates an answer and returns the result after the learning record is saved.
	 * The MCP adapter provides the user ID from the authenticated request context.
	 */
	Response askStudy(String authenticatedUserId, Request request);

	record Request(String question) {
	}

	/**
	 * Sources are QA IDs cited in the answer. Reference count is the number of
	 * distinct QA records included in the model input.
	 */
	record Response(String qaId, String answer, Domain domain, List<String> sources,
			Verification verification, int referenceCount) {
		public Response {
			sources = List.copyOf(sources);
		}
	}

}
