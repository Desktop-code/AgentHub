package com.agenthub.eval.api;

import cn.dev33.satoken.annotation.SaCheckPermission;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;

import java.lang.reflect.Method;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 线上打分接口权限注解守门。所属域：eval。
 * <p>列表与汇总用 RUN_VIEW；留进回归用 SUITE_EDIT。
 */
class EvalOnlineControllerAnnotationsTest {

    private static final Set<String> ALLOWED = Set.of(
            EvalPermissions.RUN_VIEW, EvalPermissions.SUITE_EDIT);

    /**
     * 每个映射方法必须挂且只挂一个允许的权限码。
     */
    @Test
    void everyEndpointCarriesPermissionCode() {
        int checked = 0;
        for (Method method : EvalOnlineController.class.getDeclaredMethods()) {
            boolean isEndpoint = method.getAnnotation(GetMapping.class) != null
                    || method.getAnnotation(PostMapping.class) != null;
            if (!isEndpoint) {
                continue;
            }
            SaCheckPermission annotation = method.getAnnotation(SaCheckPermission.class);
            assertNotNull(annotation, "接口缺少权限注解：" + method.getName());
            String[] values = annotation.value();
            assertEquals(1, values.length, "每个接口只对应一个权限码：" + method.getName());
            assertTrue(ALLOWED.contains(values[0]),
                    "权限码越界：" + method.getName() + " -> " + values[0]);
            checked++;
        }
        assertEquals(3, checked, "端点数量异常：" + checked);
    }

    /**
     * 查看走 run:view；留进回归走 suite:edit。
     */
    @Test
    void viewUsesRunViewAndPromoteUsesSuiteEdit() throws NoSuchMethodException {
        SaCheckPermission list = EvalOnlineController.class
                .getDeclaredMethod("page", com.agenthub.eval.api.dto.EvalOnlineScorePageReq.class)
                .getAnnotation(SaCheckPermission.class);
        assertEquals(EvalPermissions.RUN_VIEW, list.value()[0]);

        SaCheckPermission summary = EvalOnlineController.class
                .getDeclaredMethod("summary", com.agenthub.eval.api.dto.EvalOnlineSummaryReq.class)
                .getAnnotation(SaCheckPermission.class);
        assertEquals(EvalPermissions.RUN_VIEW, summary.value()[0]);

        SaCheckPermission promote = EvalOnlineController.class
                .getDeclaredMethod("promote", Long.class, com.agenthub.eval.api.dto.EvalOnlinePromoteReq.class)
                .getAnnotation(SaCheckPermission.class);
        assertEquals(EvalPermissions.SUITE_EDIT, promote.value()[0]);
    }
}
