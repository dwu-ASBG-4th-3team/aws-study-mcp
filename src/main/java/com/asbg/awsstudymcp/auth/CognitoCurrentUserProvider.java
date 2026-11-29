package com.asbg.awsstudymcp.auth;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;

@Component
@Profile("!local")
public class CognitoCurrentUserProvider implements CurrentUserProvider {

	static final String USER_ID_ATTRIBUTE = CognitoCurrentUserProvider.class.getName() + ".sub";

	@Override
	public String currentUserId() {
		if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
			Object sub = attributes.getRequest().getAttribute(USER_ID_ATTRIBUTE);
			if (sub instanceof String userId && !userId.isBlank()) {
				return userId;
			}
		}
		throw new ApiException(CommonErrorCode.UNAUTHORIZED);
	}

}
