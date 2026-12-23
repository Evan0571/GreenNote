package com.evan.framework.biz.operationlog.aspect;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Pointcut;
import org.aspectj.lang.reflect.MethodSignature;

import java.lang.reflect.Method;

@Aspect
@Slf4j
public class ApiOperationLogAspect {
    @Pointcut("@annotation(com.evan.framework.biz.operationlog.aspect.ApiOperationLog)")
    public void apiOperationLog(){}
    @Around("apiOperationLog()")
    public Object doAround(ProceedingJoinPoint joinPoint) throws Throwable {
        long startTime = System.currentTimeMillis();
        String className = joinPoint.getTarget().getClass().getName();
        String methodName = joinPoint.getSignature().getName();
        // Request and response bodies can contain credentials, tokens and personal data.
        String description=getApiOperationLogDescription(joinPoint);
        log.info("请求开始: [{}], 请求类: {}, 请求方法: {}", description, className, methodName);
        Object result = joinPoint.proceed();
        long executionTime=System.currentTimeMillis()-startTime;
        log.info("请求结束: [{}], 耗时: {}ms", description, executionTime);
        return result;
    }
    private String getApiOperationLogDescription(ProceedingJoinPoint joinPoint) {
        MethodSignature signature=(MethodSignature)joinPoint.getSignature();
        Method method=signature.getMethod();
        ApiOperationLog apiOperationLog=method.getAnnotation(ApiOperationLog.class);
        return apiOperationLog.description();
    }
}
