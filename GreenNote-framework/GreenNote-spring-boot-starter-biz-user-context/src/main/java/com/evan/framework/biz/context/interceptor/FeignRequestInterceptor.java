package com.evan.framework.biz.context.interceptor;

import com.evan.framework.biz.context.holder.LoginUserContextHolder;
import com.evan.framework.common.constant.GlobalConstants;
import feign.RequestInterceptor;
import feign.RequestTemplate;

import java.util.Objects;

//Feign 请求拦截器
public class FeignRequestInterceptor implements RequestInterceptor {

    @Override
    public void apply(RequestTemplate requestTemplate) {
        // 获取当前上下文中的用户 ID
        Long userId = LoginUserContextHolder.getUserId();

        // 若不为空，则添加到请求头中
        if (Objects.nonNull(userId)) {
            requestTemplate.header(GlobalConstants.USER_ID, String.valueOf(userId));
        }
    }
}
