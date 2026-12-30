<template>
  <div class="page">
    <PageHeader
      title="Agent 评测"
      description="套件与用例管理、跑批执行与报告、规则失败坏案回流、线上检查汇总。OpenJudge 仅为软评分，不翻转门禁。"
    />

    <el-tabs v-model="tab" class="eval-tabs" @tab-change="onTabChange">
      <!-- ========== 套件 ========== -->
      <el-tab-pane label="套件" name="suites">
        <div class="filter-bar">
          <el-form class="filter-form" inline @submit.prevent="loadSuites">
            <el-form-item label="关键字">
              <el-input v-model="suiteQ.keyword" clearable placeholder="suite_key / 名称" class="filter-input" />
            </el-form-item>
            <el-form-item>
              <el-button class="btn-query" @click="loadSuites">
                <el-icon class="btn-icon"><Search /></el-icon>
                查询
              </el-button>
              <el-button v-if="user.hasPerm('eval:suite:edit')" type="primary" @click="openSuiteCreate">
                新建套件
              </el-button>
            </el-form-item>
          </el-form>
        </div>
        <section class="panel">
          <el-table
            v-loading="suiteLoading"
            :data="suites"
            empty-text="暂无评测套件"
            class="eval-table"
          >
            <el-table-column v-bind="indexColumnProps" />
            <el-table-column prop="suiteKey" label="键" min-width="140" align="center" show-overflow-tooltip />
            <el-table-column prop="name" label="名称" min-width="160" align="center" show-overflow-tooltip />
            <el-table-column prop="currentVersion" label="版本" min-width="80" align="center" />
            <!-- 状态直接用开关：点击即调 PUT 元数据接口启停，不升版、不改 cases -->
            <el-table-column label="状态" min-width="110" align="center">
              <template #default="{ row }">
                <el-tooltip :content="suiteSwitchTip(row)" placement="top">
                  <span class="switch-cell">
                    <el-switch
                      :model-value="row.enabled === 1"
                      :loading="suiteTogglingId === row.id"
                      :disabled="row.readOnly || !user.hasPerm('eval:suite:edit')"
                      @change="onToggleSuiteEnabled(row, $event)"
                    />
                    <span class="switch-text">{{ row.enabled === 1 ? '启用' : '停用' }}</span>
                  </span>
                </el-tooltip>
              </template>
            </el-table-column>
            <el-table-column prop="updateTime" label="更新时间" min-width="170" align="center">
              <template #default="{ row }">{{ formatDateTime(row.updateTime) }}</template>
            </el-table-column>
            <el-table-column label="操作" min-width="160" align="center" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" @click="openSuiteDetail(row)">用例</el-button>
                <el-button
                  v-if="user.hasPerm('eval:suite:edit') && !row.readOnly"
                  link
                  type="primary"
                  @click="openImport(row)"
                >
                  导入
                </el-button>
              </template>
            </el-table-column>
          </el-table>
          <TablePager
            v-model:current="suiteQ.current"
            v-model:size="suiteQ.size"
            :total="suiteTotal"
            @change="loadSuites"
          />
        </section>
      </el-tab-pane>

      <!-- ========== 跑批 ========== -->
      <el-tab-pane label="跑批" name="runs">
        <div class="filter-bar">
          <el-form class="filter-form" inline @submit.prevent="loadRuns">
            <el-form-item label="状态">
              <el-select v-model="runQ.status" clearable placeholder="全部" class="filter-select">
                <el-option v-for="s in RUN_STATUS" :key="s" :label="s" :value="s" />
              </el-select>
            </el-form-item>
            <el-form-item label="套件">
              <el-select v-model="runQ.suiteId" clearable filterable placeholder="全部" class="filter-select">
                <el-option
                  v-for="s in suiteOptions"
                  :key="s.id"
                  :label="`${s.name} (${s.suiteKey})`"
                  :value="s.id"
                />
              </el-select>
            </el-form-item>
            <el-form-item>
              <el-button class="btn-query" @click="loadRuns">
                <el-icon class="btn-icon"><Search /></el-icon>
                查询
              </el-button>
              <el-button v-if="user.hasPerm('eval:run:trigger')" type="primary" @click="openRunCreate">
                创建跑批
              </el-button>
            </el-form-item>
          </el-form>
        </div>
        <section class="panel">
          <el-table v-loading="runLoading" :data="runs" empty-text="暂无跑批" class="eval-table">
            <el-table-column prop="id" label="ID" min-width="40" align="center" />
            <el-table-column label="套件" min-width="260" align="center" show-overflow-tooltip>
              <template #default="{ row }">
                <!-- 单行：名称 + 版本 Tag，避免换行叠字 -->
                <el-tooltip :content="suiteTooltip(row)" placement="top">
                  <span class="cell-inline">
                    <span class="cell-main">{{ suitePrimary(row) }}</span>
                    <el-tag size="small" type="info" effect="plain" class="cell-tag">
                      v{{ row.suiteVersion }}
                    </el-tag>
                  </span>
                </el-tooltip>
              </template>
            </el-table-column>
            <el-table-column label="被测对象" min-width="220" align="center" show-overflow-tooltip>
              <template #default="{ row }">
                <el-tooltip :content="targetTooltip(row)" placement="top">
                  <span class="cell-inline">
                    <span class="cell-main">{{ targetPrimary(row) }}</span>
                    <el-tag size="small" type="info" effect="plain" class="cell-tag">
                      #{{ targetIdOf(row) ?? '—' }}
                    </el-tag>
                  </span>
                </el-tooltip>
              </template>
            </el-table-column>
            <!-- 打分模型：只影响软评分，不影响门禁；空 = 仅规则门禁 -->
            <el-table-column label="打分模型" min-width="150" align="center" show-overflow-tooltip>
              <template #default="{ row }">
                <el-tooltip :content="judgeModelTooltip(row)" placement="top">
                  <span :class="{ 'judge-off': !row.judgeModelInstanceId }">
                    {{ judgeModelLabel(row) }}
                  </span>
                </el-tooltip>
              </template>
            </el-table-column>
            <el-table-column label="状态" min-width="120" align="center">
              <template #default="{ row }">
                <el-tooltip :content="statusTip(row)" placement="top">
                  <el-tag size="small" :type="statusTagType(row.status)" effect="light">
                    {{ row.status }}
                  </el-tag>
                </el-tooltip>
              </template>
            </el-table-column>
            <el-table-column label="门禁" min-width="80" align="center">
              <template #default="{ row }">
                <span v-if="row.gatePassed == null">—</span>
                <span v-else-if="row.gatePassed === 1" class="gate-ok">通过</span>
                <span v-else class="gate-fail">未过</span>
              </template>
            </el-table-column>
            <el-table-column label="通过率" min-width="120" align="center">
              <template #default="{ row }">{{ passRate(row) }}</template>
            </el-table-column>
            <el-table-column prop="createTime" label="创建时间" min-width="180" align="center">
              <template #default="{ row }">{{ formatDateTime(row.createTime) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="140" align="center" fixed="right">
              <template #default="{ row }">
                <el-button
                  v-if="user.hasPerm('eval:run:trigger') && row.status === 'PENDING'"
                  link
                  type="primary"
                  :loading="executingId === row.id"
                  @click="onExecute(row)"
                >
                  执行
                </el-button>
                <el-button v-if="user.hasPerm('eval:run:view')" link type="primary" @click="openRunDetail(row)">
                  详情
                </el-button>
                <el-button
                  v-if="user.hasPerm('eval:run:cancel') && canCancel(row.status)"
                  link
                  type="danger"
                  @click="onCancel(row)"
                >
                  取消
                </el-button>
              </template>
            </el-table-column>
          </el-table>
          <TablePager
            v-model:current="runQ.current"
            v-model:size="runQ.size"
            :total="runTotal"
            @change="loadRuns"
          />
        </section>
      </el-tab-pane>

      <!-- ========== 坏案 ========== -->
      <el-tab-pane label="坏案" name="bad">
        <div class="filter-bar">
          <el-form class="filter-form" inline @submit.prevent="loadBad">
            <el-form-item>
              <el-radio-group v-model="badQ.kind" @change="onBadKindChange">
                <el-radio-button label="ALL">全部</el-radio-button>
                <el-radio-button label="PENDING_ASSERT">待补断言</el-radio-button>
                <el-radio-button label="FAIL">规则失败</el-radio-button>
              </el-radio-group>
            </el-form-item>
            <el-form-item label="含 ERROR">
              <el-switch v-model="badQ.includeError" @change="loadBad" />
            </el-form-item>
            <el-form-item>
              <el-button class="btn-query" @click="loadBad">
                <el-icon class="btn-icon"><Search /></el-icon>
                查询
              </el-button>
            </el-form-item>
          </el-form>
        </div>
        <section class="panel">
          <el-table
            v-loading="badLoading"
            :data="badCases"
            empty-text="暂无坏案"
            class="eval-table"
          >
            <el-table-column label="用例" min-width="160" align="center" show-overflow-tooltip>
              <template #default="{ row }">{{ row.title || row.caseKey }}</template>
            </el-table-column>
            <el-table-column label="来源" min-width="140" align="center" show-overflow-tooltip>
              <template #default="{ row }">跑批 #{{ row.runId }}</template>
            </el-table-column>
            <el-table-column label="原始输入" min-width="200" align="center" show-overflow-tooltip>
              <template #default="{ row }">{{ inputPreview(row.input) }}</template>
            </el-table-column>
            <el-table-column label="断言" min-width="120" align="center">
              <template #default="{ row }">
                {{ row.verdict === 'PENDING_ASSERT' ? '还没有断言' : '已有规则检查' }}
              </template>
            </el-table-column>
            <el-table-column label="状态" min-width="110" align="center">
              <template #default="{ row }">
                <el-tag size="small" :type="verdictTagType(row.verdict)" effect="light">
                  {{ verdictLabel(row.verdict) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="操作" min-width="200" align="center" fixed="right">
              <template #default="{ row }">
                <el-button
                  v-if="row.verdict === 'PENDING_ASSERT' && user.hasPerm('eval:suite:edit')"
                  link
                  type="primary"
                  @click="openFillAssert(row)"
                >
                  补断言
                </el-button>
                <el-button
                  v-if="user.hasPerm('eval:suite:edit')"
                  link
                  type="primary"
                  @click="openPromote(row)"
                >
                  回流套件
                </el-button>
                <el-button
                  link
                  type="primary"
                  :disabled="!row.traceId"
                  @click="openTraceDrawer(row)"
                >
                  执行链路
                </el-button>
              </template>
            </el-table-column>
          </el-table>
          <TablePager
            v-model:current="badQ.current"
            v-model:size="badQ.size"
            :total="badTotal"
            @change="loadBad"
          />
        </section>
      </el-tab-pane>

      <!-- ========== 对比 ========== -->
      <el-tab-pane label="对比" name="compare">
        <div class="filter-bar">
          <el-form class="filter-form" inline @submit.prevent="onCompare">
            <el-form-item label="改前">
              <el-select
                v-model="compareForm.beforeRunId"
                filterable
                clearable
                placeholder="选择改前跑批"
                class="filter-select-wide"
              >
                <el-option
                  v-for="r in compareRunOptions"
                  :key="`b-${r.id}`"
                  :label="compareRunLabel(r)"
                  :value="r.id"
                />
              </el-select>
            </el-form-item>
            <el-form-item label="改后">
              <el-select
                v-model="compareForm.afterRunId"
                filterable
                clearable
                placeholder="选择改后跑批"
                class="filter-select-wide"
              >
                <el-option
                  v-for="r in compareRunOptions"
                  :key="`a-${r.id}`"
                  :label="compareRunLabel(r)"
                  :value="r.id"
                />
              </el-select>
            </el-form-item>
            <el-form-item>
              <el-button type="primary" :loading="compareLoading" @click="onCompare">开始对比</el-button>
            </el-form-item>
          </el-form>
        </div>
        <section class="panel">
          <el-alert
            v-if="compareResult && !compareResult.comparable"
            type="warning"
            :closable="false"
            :title="compareResult.reason || '这两次跑批不能对比'"
            class="compare-block"
          />
          <template v-else-if="compareResult?.comparable">
            <div class="compare-head">
              <p class="compare-delta">
                改后比改前
                <template v-if="(compareResult.extraFailCount ?? 0) > 0">
                  多了 <strong class="gate-fail">{{ compareResult.extraFailCount }}</strong> 条失败
                </template>
                <template v-else-if="(compareResult.extraFailCount ?? 0) < 0">
                  少了 <strong class="gate-ok">{{ Math.abs(compareResult.extraFailCount ?? 0) }}</strong> 条失败
                </template>
                <template v-else>失败条数没有变化</template>
              </p>
              <el-radio-group v-model="compareFilter" size="small">
                <el-radio-button label="WORSE">变差 {{ compareResult.worseCount ?? 0 }}</el-radio-button>
                <el-radio-button label="FIXED">修复 {{ compareResult.fixedCount ?? 0 }}</el-radio-button>
                <el-radio-button label="SAME">不变 {{ compareResult.sameCount ?? 0 }}</el-radio-button>
                <el-radio-button label="ERROR">出错 {{ compareResult.errorCount ?? 0 }}</el-radio-button>
              </el-radio-group>
            </div>
            <el-empty v-if="filteredCompareItems.length === 0" description="这一类没有用例" :image-size="64" />
            <article v-for="item in filteredCompareItems" :key="item.caseKey" class="compare-card">
              <header class="compare-card-head">
                <div>
                  <strong>{{ item.title || item.caseKey }}</strong>
                  <span class="meta-muted">{{ targetPrimary({ targetType: item.targetType, targetId: item.targetId }) }}</span>
                </div>
                <el-tag size="small" :type="changeTagType(item.change)" effect="light">
                  {{ changeLabel(item.change) }}
                  · {{ verdictLabel(item.before?.verdict) }} → {{ verdictLabel(item.after?.verdict) }}
                </el-tag>
              </header>
              <div class="compare-sides">
                <div class="compare-side">
                  <h4>改前 · 跑批 #{{ item.before?.runId }}</h4>
                  <p>判定 {{ verdictLabel(item.before?.verdict) }}</p>
                  <p>输入 {{ jsonPreview(item.before?.input) }}</p>
                  <p>期望 {{ jsonPreview(item.before?.expect) }}</p>
                  <p>实际 {{ item.before?.actual || '—' }}</p>
                  <el-button
                    link
                    type="primary"
                    :disabled="!item.before?.traceId"
                    @click="openTraceDrawer({
                      traceId: item.before?.traceId,
                      sessionId: item.before?.sessionId,
                      runId: item.before?.runId,
                      resultId: item.before?.resultId
                    })"
                  >
                    查看改前执行链路
                  </el-button>
                </div>
                <div class="compare-side">
                  <h4>改后 · 跑批 #{{ item.after?.runId }}</h4>
                  <p>判定 {{ verdictLabel(item.after?.verdict) }}</p>
                  <p>输入 {{ jsonPreview(item.after?.input) }}</p>
                  <p>期望 {{ jsonPreview(item.after?.expect) }}</p>
                  <p>实际 {{ item.after?.actual || '—' }}</p>
                  <el-button
                    link
                    type="primary"
                    :disabled="!item.after?.traceId"
                    @click="openTraceDrawer({
                      traceId: item.after?.traceId,
                      sessionId: item.after?.sessionId,
                      runId: item.after?.runId,
                      resultId: item.after?.resultId
                    })"
                  >
                    查看改后执行链路
                  </el-button>
                </div>
              </div>
            </article>
          </template>
          <el-empty v-else description="选择同一套件版本、同一被测对象的两次跑批后开始对比" :image-size="72" />
        </section>
      </el-tab-pane>

      <!-- ========== 线上 ========== -->
      <el-tab-pane label="线上" name="online">
        <div class="filter-bar">
          <el-form class="filter-form" inline @submit.prevent="loadOnline">
            <el-form-item label="粒度">
              <el-select v-model="onlineQ.grain" class="filter-select">
                <el-option label="按天" value="day" />
                <el-option label="按周" value="week" />
              </el-select>
            </el-form-item>
            <el-form-item label="时间">
              <el-date-picker
                v-model="onlineQ.range"
                type="daterange"
                value-format="YYYY-MM-DD"
                start-placeholder="开始日期"
                end-placeholder="结束日期"
                class="filter-select-wide"
              />
            </el-form-item>
            <el-form-item label="对象类型">
              <el-select v-model="onlineQ.targetType" clearable placeholder="全部" class="filter-select">
                <el-option label="Agent" value="AGENT" />
                <el-option label="方案" value="MA" />
                <el-option label="工作流" value="WORKFLOW" />
              </el-select>
            </el-form-item>
            <el-form-item label="对象 ID">
              <el-input v-model="onlineQ.targetIdText" clearable placeholder="可空" class="filter-input" />
            </el-form-item>
            <el-form-item label="判定">
              <el-select v-model="onlineQ.verdict" clearable placeholder="全部" class="filter-select">
                <el-option label="通过" value="PASS" />
                <el-option label="失败" value="FAIL" />
                <el-option label="出错" value="ERROR" />
              </el-select>
            </el-form-item>
            <el-form-item>
              <el-button class="btn-query" @click="loadOnline">
                <el-icon class="btn-icon"><Search /></el-icon>
                查询
              </el-button>
            </el-form-item>
          </el-form>
        </div>
        <section class="panel">
          <p class="hint">汇总数字来自已经留下的线上打分记录。只查看，不做告警。</p>
          <el-table
            v-loading="onlineLoading"
            :data="onlineBuckets"
            empty-text="这段时间还没有线上打分"
            class="eval-table"
          >
            <el-table-column prop="period" label="时间" min-width="120" align="center" />
            <el-table-column label="通过情况" min-width="160" align="center">
              <template #default="{ row }">
                {{ row.passed }}/{{ row.total }}（{{ Math.round((row.passRate || 0) * 100) }}%）
              </template>
            </el-table-column>
            <el-table-column prop="failed" label="失败" min-width="70" align="center" />
            <el-table-column prop="errored" label="出错" min-width="70" align="center" />
            <el-table-column label="失败原因" min-width="220" align="center" show-overflow-tooltip>
              <template #default="{ row }">{{ failReasonText(row.failReasons) }}</template>
            </el-table-column>
            <el-table-column label="平均耗时" min-width="100" align="center">
              <template #default="{ row }">{{ avgText(row.avgLatencyMs, 'ms') }}</template>
            </el-table-column>
            <el-table-column label="模型调用" min-width="90" align="center">
              <template #default="{ row }">{{ avgText(row.avgLlmCallCount) }}</template>
            </el-table-column>
            <el-table-column label="工具调用" min-width="90" align="center">
              <template #default="{ row }">{{ avgText(row.avgToolCallCount) }}</template>
            </el-table-column>
          </el-table>
        </section>
        <section class="panel">
          <el-table
            v-loading="onlineLoading"
            :data="onlineScores"
            empty-text="暂无线上打分"
            class="eval-table"
          >
            <el-table-column label="结束时间" min-width="160" align="center">
              <template #default="{ row }">{{ formatDateTime(row.finishedTime) }}</template>
            </el-table-column>
            <el-table-column label="被测对象" min-width="140" align="center">
              <template #default="{ row }">{{ targetPrimary(row) }}</template>
            </el-table-column>
            <el-table-column label="判定" min-width="90" align="center">
              <template #default="{ row }">
                <el-tag size="small" :type="statusTagType(row.verdict)" effect="light">
                  {{ verdictLabel(row.verdict) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="原始输入" min-width="180" align="center" show-overflow-tooltip>
              <template #default="{ row }">{{ inputPreview(row.input) }}</template>
            </el-table-column>
            <el-table-column label="耗时" min-width="80" align="center">
              <template #default="{ row }">{{ row.latencyMs == null ? '—' : `${row.latencyMs}ms` }}</template>
            </el-table-column>
            <el-table-column label="模型/工具" min-width="90" align="center">
              <template #default="{ row }">{{ row.llmCallCount ?? '—' }}/{{ row.toolCallCount ?? '—' }}</template>
            </el-table-column>
            <el-table-column label="操作" min-width="200" align="center" fixed="right">
              <template #default="{ row }">
                <el-button
                  link
                  type="primary"
                  :disabled="!row.traceId"
                  @click="openTraceDrawer({
                    traceId: row.traceId,
                    sessionId: row.sessionId == null ? null : String(row.sessionId)
                  })"
                >
                  执行链路
                </el-button>
                <el-button
                  v-if="(row.verdict === 'FAIL' || row.verdict === 'ERROR') && user.hasPerm('eval:suite:edit')"
                  link
                  type="primary"
                  @click="openOnlinePromote(row)"
                >
                  留进回归
                </el-button>
              </template>
            </el-table-column>
          </el-table>
          <TablePager
            v-model:current="onlineQ.current"
            v-model:size="onlineQ.size"
            :total="onlineTotal"
            @change="reloadOnlineScores"
          />
        </section>
      </el-tab-pane>
    </el-tabs>

    <!-- 套件详情抽屉 -->
    <el-drawer v-model="suiteDetailOpen" :title="suiteDetailTitle" size="680px" destroy-on-close>
      <el-table :data="suiteCases" empty-text="该版本无用例" size="small" class="eval-table">
        <el-table-column prop="caseKey" label="键" min-width="120" align="center" />
        <el-table-column prop="title" label="标题" min-width="140" align="center" show-overflow-tooltip />
        <el-table-column label="被测对象" min-width="100" align="center">
          <template #default="{ row }">{{ targetTypeLabel(row.targetType) }}</template>
        </el-table-column>
        <el-table-column label="标签" min-width="120" align="center">
          <template #default="{ row }">
            <el-tag v-for="t in row.tags || []" :key="t" size="small" class="tag">{{ t }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="启用" min-width="70" align="center">
          <template #default="{ row }">{{ row.enabled === 0 ? '否' : '是' }}</template>
        </el-table-column>
        <el-table-column label="断言" min-width="110" align="center">
          <template #default="{ row }">{{ caseAssertLabel(row) }}</template>
        </el-table-column>
      </el-table>
      <p class="hint">编辑用例须走升版接口；请用「导入」或回流写入，勿直改历史版本行。</p>
    </el-drawer>

    <!-- 跑批详情抽屉 -->
    <el-drawer
      v-model="runDetailOpen"
      :title="runDetailTitle"
      size="720px"
      destroy-on-close
      @closed="stopPoll"
    >
      <div v-if="runDetail" class="detail-meta">
        <el-tag size="small" :type="statusTagType(runDetail.status)" effect="light">
          {{ runDetail.status }}
        </el-tag>
        <span>门禁 {{ gateText(runDetail.gatePassed) }}</span>
        <span>打分模型 {{ judgeModelLabel(runDetail) }}</span>
        <span>被测对象 {{ targetPrimary(runDetail) }}</span>
        <span>重复 {{ runDetail.repeatCount && runDetail.repeatCount > 0 ? runDetail.repeatCount : 1 }} 次</span>
        <span>{{ passRate(runDetail) }}</span>
        <span v-if="runDetail.createTime" class="meta-muted">{{ formatDateTime(runDetail.createTime) }}</span>
        <el-button v-if="user.hasPerm('eval:run:view')" size="small" @click="loadReport">刷新报告</el-button>
      </div>
      <el-table
        v-loading="resultLoading"
        :data="runResults"
        size="small"
        empty-text="暂无结果"
        class="eval-table"
        row-key="id"
      >
        <el-table-column type="expand">
          <template #default="{ row }">
            <div v-if="repeatsOf(row).length" class="turn-box">
              <div v-for="item in repeatsOf(row)" :key="item.index" class="turn-row">
                <span>第 {{ item.index }} 次</span>
                <span>{{ verdictLabel(item.verdict) }}</span>
                <span>输入 {{ jsonPreview(item.input) }}</span>
                <span>实际 {{ item.actual || '—' }}</span>
                <el-button
                  v-if="item.traceId"
                  link
                  type="primary"
                  @click="openTraceDrawer({
                    traceId: item.traceId,
                    sessionId: item.sessionId || row.sessionId,
                    runId: row.runId,
                    resultId: row.id
                  })"
                >
                  查看
                </el-button>
              </div>
            </div>
            <div v-if="turnsOf(row).length" class="turn-box">
              <div v-for="turn in turnsOf(row)" :key="turn.index" class="turn-row">
                <span>第 {{ turn.index }} 轮</span>
                <span>{{ verdictLabel(turn.verdict) || turn.status || '—' }}</span>
                <span>{{ turn.ruleSummary || turn.finalAnswer || '—' }}</span>
                <el-button
                  v-if="turn.traceId"
                  link
                  type="primary"
                  @click="openTraceDrawer({
                    traceId: turn.traceId,
                    sessionId: turn.sessionId || row.sessionId,
                    runId: row.runId,
                    resultId: row.id
                  })"
                >
                  查看
                </el-button>
              </div>
            </div>
            <div v-if="workflowArtifactOf(row)" class="turn-box">
              <p>是否到达终态：{{ workflowArtifactOf(row)?.reachedTerminal ? '是' : '否' }}</p>
              <p>最终输出：{{ workflowArtifactOf(row)?.finalAnswer || '—' }}</p>
              <p>经过的节点：{{ workflowArtifactOf(row)?.nodesText || '—' }}</p>
              <p>留下的文件：{{ workflowArtifactOf(row)?.filesText || '—' }}</p>
              <p v-if="workflowArtifactOf(row)?.workflowRunId">工作流运行：{{ workflowArtifactOf(row)?.workflowRunId }}</p>
            </div>
            <p v-else-if="!turnsOf(row).length && !repeatsOf(row).length" class="hint">单轮用例没有分轮结果。</p>
          </template>
        </el-table-column>
        <el-table-column label="用例" min-width="200" align="center" show-overflow-tooltip>
          <template #default="{ row }">
            <span>{{ row.title || row.caseKey }}</span>
            <el-tag v-if="turnsOf(row).length > 1" size="small" class="cell-tag">多轮</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="判定" min-width="110" align="center">
          <template #default="{ row }">{{ caseSummaryLabel(row) }}</template>
        </el-table-column>
        <el-table-column label="规则" min-width="80" align="center">
          <template #default="{ row }">{{ rulePassedText(row) }}</template>
        </el-table-column>
        <el-table-column label="Judge" min-width="100" align="center">
          <template #default="{ row }">{{ ojStatusText(row.openjudgeStatus) }}</template>
        </el-table-column>
        <el-table-column label="分数" min-width="60" align="center">
          <template #default="{ row }">{{ ojScoreOf(row) }}</template>
        </el-table-column>
        <el-table-column prop="latencyMs" label="耗时ms" min-width="60" align="center" />
        <el-table-column label="执行链路" min-width="100" align="center">
          <template #default="{ row }">
            <el-button
              v-if="row.traceId"
              link
              type="primary"
              @click="openTraceDrawer(row)"
            >
              查看
            </el-button>
            <span v-else>—</span>
          </template>
        </el-table-column>
      </el-table>
      <div class="report-box">
        <div class="report-head">
          <h3>报告</h3>
        </div>
        <p class="hint">规则失败 ≠ Judge 不可用。gate_passed 仅由规则决定。</p>
        <el-empty v-if="!reportJson" description="跑完后生成报告" :image-size="64" />
        <!-- 复制入口贴在 JSON 框内的右上角：框内定位，不占标题行 -->
        <div v-else class="report-frame">
          <el-button
            v-if="reportText"
            class="report-copy"
            size="small"
            circle
            title="复制报告 JSON"
            aria-label="复制报告 JSON"
            @click="copyReport"
          >
            <el-icon :size="14"><CopyDocument /></el-icon>
          </el-button>
          <pre class="report-pre">{{ reportText }}</pre>
        </div>
      </div>
    </el-drawer>

    <!-- 新建套件：每次打开重置 -->
    <el-dialog
      v-model="suiteCreateOpen"
      title="新建套件"
      width="520px"
      destroy-on-close
      @open="resetSuiteForm"
    >
      <el-form label-width="72px">
        <el-form-item label="键" required>
          <el-input
            v-model="suiteForm.suiteKey"
            placeholder="例：biz.qa.refund_cs"
          />
          <p class="field-tip">
            格式：域.场景.名称；仅字母、数字、点、下划线、中划线（与后端一致）；禁空格与中文。例
            <code>biz.qa.refund_cs</code>
          </p>
        </el-form-item>
        <el-form-item label="名称" required>
          <el-input v-model="suiteForm.name" />
        </el-form-item>
        <el-form-item label="说明">
          <el-input v-model="suiteForm.description" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="suiteCreateOpen = false">取消</el-button>
        <el-button type="primary" :loading="suiteSaving" @click="onCreateSuite">创建</el-button>
      </template>
    </el-dialog>

    <!-- 导入 JSON：打开时回显当前套件原 JSON；提供一键清空 -->
    <el-dialog v-model="importOpen" title="导入套件 JSON（升版）" width="640px" destroy-on-close>
      <div v-loading="importLoading" class="import-body">
        <div class="import-toolbar">
          <el-button size="small" @click="clearImportText">一键清空</el-button>
        </div>
        <p class="field-tip">粘贴套件 JSON。用例里可写被测对象类型：Agent、方案或工作流。</p>
        <el-input
          v-model="importText"
          type="textarea"
          :rows="14"
          placeholder="粘贴 EvalSuiteSpec JSON；打开时会回显当前套件"
        />
      </div>
      <template #footer>
        <el-button @click="importOpen = false">取消</el-button>
        <el-button type="primary" :loading="importSaving" @click="onImportJson">导入并升版</el-button>
      </template>
    </el-dialog>

    <!-- 创建跑批：每次打开重置，避免残留 -->
    <el-dialog
      v-model="runCreateOpen"
      title="创建跑批"
      width="520px"
      destroy-on-close
      @open="resetRunForm"
    >
      <el-form label-width="100px">
        <el-form-item label="套件" required>
          <el-select v-model="runForm.suiteId" filterable class="full" placeholder="请选择套件">
            <el-option
              v-for="s in suiteOptions"
              :key="s.id"
              :label="`${s.name} · v${s.currentVersion}`"
              :value="s.id"
              :disabled="s.enabled === 0"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="被测对象" required>
          <el-radio-group v-model="runForm.targetType" @change="onRunTargetTypeChange">
            <el-radio-button label="AGENT">Agent</el-radio-button>
            <el-radio-button label="MA">方案</el-radio-button>
            <el-radio-button label="WORKFLOW">工作流</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item :label="targetTypeLabel(runForm.targetType)" required>
          <el-select v-model="runForm.targetId" filterable class="full" :placeholder="`请选择${targetTypeLabel(runForm.targetType)}`">
            <el-option
              v-for="opt in runTargetOptions"
              :key="opt.id"
              :label="opt.name"
              :value="opt.id"
            />
          </el-select>
          <p class="field-tip">
            可选 Agent、方案或工作流。一次跑批只执行与这次被测对象同类的用例。
          </p>
        </el-form-item>
        <!-- 可选打分模型：清空 = 只跑规则门禁；选择 = 用该 CHAT 实例做软评分 -->
        <el-form-item label="重复次数">
          <el-input-number v-model="runForm.repeatCount" :min="1" :max="20" :step="1" />
          <p class="field-tip">同一条用例重复运行几次。不改则仍只运行一次。用来区分偶然通过和稳定通过。</p>
        </el-form-item>
        <el-form-item label="打分模型">
          <el-select
            v-model="runForm.judgeModelInstanceId"
            filterable
            clearable
            class="full"
            placeholder="不打分（仅规则门禁）"
          >
            <el-option
              v-for="m in judgeOptions"
              :key="m.id"
              :label="`${m.displayName} · ${m.modelId}`"
              :value="m.id"
            />
          </el-select>
          <p class="field-tip">
            不选则只跑规则门禁；选择后用该模型做软评分（不影响门禁通过与否）。
            <span v-if="judgeOptions.length === 0">当前没有可用的 CHAT 模型实例。</span>
          </p>
        </el-form-item>
        <el-form-item label="创建后执行">
          <el-switch v-model="runForm.executeNow" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="runCreateOpen = false">取消</el-button>
        <el-button type="primary" :loading="runCreating" @click="onCreateRun">创建</el-button>
      </template>
    </el-dialog>

    <!-- 回流 -->
    <el-dialog v-model="promoteOpen" title="坏案回流到套件" width="520px" destroy-on-close @open="ensureSuiteOptions">
      <el-form label-width="100px">
        <el-form-item label="目标套件" required>
          <el-select v-model="promoteForm.suiteId" filterable class="full">
            <el-option
              v-for="s in suiteOptions.filter((x) => !x.readOnly)"
              :key="s.id"
              :label="s.name"
              :value="s.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="case_key">
          <el-input v-model="promoteForm.caseKey" placeholder="空则自动生成 bc-..." />
        </el-form-item>
        <el-form-item label="标题">
          <el-input v-model="promoteForm.title" />
        </el-form-item>
        <el-form-item label="原始输入">
          <el-input :model-value="promoteForm.inputText" type="textarea" :rows="3" readonly />
          <p class="field-tip">带回原始输入，不用占位文字。</p>
        </el-form-item>
        <el-form-item label="断言">
          <el-input :model-value="promoteForm.assertionHint" readonly />
          <p class="field-tip">没有断言时标「待补断言」，不显示成通过，补好前不进门禁。</p>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="promoteForm.note" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="promoteOpen = false">取消</el-button>
        <el-button type="primary" :loading="promoteSaving" @click="onPromote">升版写入</el-button>
      </template>
    </el-dialog>

    <!-- 线上失败留进回归：写入后仍是待补断言 -->
    <el-dialog v-model="onlinePromoteOpen" title="线上失败留进回归用例" width="520px" destroy-on-close @open="ensureSuiteOptions">
      <el-form label-width="100px">
        <el-form-item label="目标套件" required>
          <el-select v-model="onlinePromoteForm.suiteId" filterable class="full">
            <el-option
              v-for="s in suiteOptions.filter((x) => !x.readOnly)"
              :key="s.id"
              :label="s.name"
              :value="s.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="case_key">
          <el-input v-model="onlinePromoteForm.caseKey" placeholder="空则自动生成 ol-..." />
        </el-form-item>
        <el-form-item label="标题">
          <el-input v-model="onlinePromoteForm.title" />
        </el-form-item>
        <el-form-item label="原始输入">
          <el-input :model-value="onlinePromoteForm.inputText" type="textarea" :rows="4" readonly />
          <p class="field-tip">带回原始输入；多轮会带回前文。同时保留对象类型和追踪指针。</p>
        </el-form-item>
        <el-form-item label="断言">
          <el-input model-value="待补断言" readonly />
          <p class="field-tip">写入后标「待补断言」，不算通过，补好前不进门禁。</p>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="onlinePromoteForm.note" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="onlinePromoteOpen = false">取消</el-button>
        <el-button type="primary" :loading="onlinePromoteSaving" @click="onOnlinePromote">升版写入</el-button>
      </template>
    </el-dialog>

    <!-- 补断言：保存前仍是待补断言 -->
    <el-dialog v-model="fillOpen" :title="fillTitle" width="560px" destroy-on-close>
      <el-form label-width="100px">
        <el-form-item label="原始输入">
          <el-input :model-value="fillForm.inputText" type="textarea" :rows="3" readonly />
        </el-form-item>
        <el-form-item label="检查" required>
          <el-input
            v-model="fillForm.assertionsText"
            type="textarea"
            :rows="6"
            placeholder="粘贴断言 JSON 数组"
          />
          <p class="field-tip">填写规则检查的 JSON 数组。保存前仍是「待补断言」。</p>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="fillOpen = false">取消</el-button>
        <el-button type="primary" :loading="fillSaving" @click="onFillAssert">保存断言</el-button>
      </template>
    </el-dialog>

    <!-- 执行链路右拉：跑批详情「查看」与坏案 Trace 共用 -->
    <TraceLinkDrawer
      v-model="traceDrawerOpen"
      :trace-id="traceCtx.traceId"
      :session-id="traceCtx.sessionId"
      :run-id="traceCtx.runId"
      :result-id="traceCtx.resultId"
    />
  </div>
</template>

<script setup lang="ts">
/**
 * 评测控制台。所属域：eval。
 * 单路由四 Tabs：套件 / 跑批 / 坏案 / 对比；薄 FE 调既有 API。
 * Trace 统一走 TraceLinkDrawer（禁跳 /ops/traces）；套件/被测对象名由 FE 字典拼接。
 * 跑批进度用轮询 GET run（禁 SSE）；卸载须 clearInterval。
 */
import { computed, onActivated, onBeforeUnmount, onDeactivated, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { CopyDocument, Search } from '@element-plus/icons-vue'
import PageHeader from '@/components/PageHeader.vue'
import TablePager from '@/components/TablePager.vue'
import { useListIndexColumn } from '@/composables/listIndex'
import TraceLinkDrawer from '@/components/obs/TraceLinkDrawer.vue'
import {
  cancelEvalRun,
  compareEvalRuns,
  createEvalRun,
  createEvalSuite,
  executeEvalRun,
  fillEvalAssertions,
  getEvalReport,
  getEvalRun,
  getEvalSuite,
  importEvalSuite,
  pageEvalBadCases,
  pageEvalRunResults,
  pageEvalRuns,
  pageEvalSuites,
  pageEvalOnlineScores,
  promoteEvalOnline,
  promoteFromResult,
  summarizeEvalOnline,
  updateEvalSuite
} from '@/api/eval'
import { pageAgents } from '@/api/agent'
import { pageMaDefs } from '@/api/ma'
import { pageWorkflowDefs } from '@/api/workflow'
import { pageInstances } from '@/api/model'
import { useUserStore } from '@/stores/user'
import { formatDateTime } from '@/utils/datetime'
import type { AgentCard } from '@/types/agent'
import type { MaDefRow } from '@/types/ma'
import type { WorkflowDefRow } from '@/types/workflow'
import type { InstanceRow } from '@/types/model'
import { normalizeCapability } from '@/types/model'
import type {
  EvalBadCaseRow,
  EvalCaseRow,
  EvalCompareItem,
  EvalCompareResp,
  EvalJson,
  EvalResultRow,
  EvalRunRow,
  EvalSuiteDetail,
  EvalSuiteRow,
  EvalOnlineScoreRow,
  EvalOnlineSummaryBucket
} from '@/types/eval'

defineOptions({ name: 'EvalConsole' })

const user = useUserStore()
const tab = ref('suites')
const RUN_STATUS = ['PENDING', 'RUNNING', 'SUCCEEDED', 'FAILED', 'PARTIAL', 'CANCELING']

const suiteLoading = ref(false)
const suites = ref<EvalSuiteRow[]>([])
const suiteTotal = ref(0)
/** 正在切换启停的套件 id；用于单行 loading，避免整表转圈 */
const suiteTogglingId = ref<number | null>(null)
/** 默认每页 10；可选 10/20/50/100 由 TablePager 统一提供 */
const suiteQ = reactive({ current: 1, size: 10, keyword: '' })
/** 套件表最左「序号」列；跨页连续，仅前端展示（跑批 / 坏案表不在本刀范围） */
const { indexColumnProps } = useListIndexColumn(() => suiteQ.current, () => suiteQ.size)
const suiteOptions = ref<EvalSuiteRow[]>([])

const runLoading = ref(false)
const runs = ref<EvalRunRow[]>([])
const runTotal = ref(0)
const runQ = reactive<{ current: number; size: number; status?: string; suiteId?: number }>({
  current: 1,
  size: 10
})
const executingId = ref<number | null>(null)

const badLoading = ref(false)
const badCases = ref<EvalBadCaseRow[]>([])
const badTotal = ref(0)
const badQ = reactive({ current: 1, size: 10, kind: 'ALL', includeError: false })

const compareLoading = ref(false)
const compareRunOptions = ref<EvalRunRow[]>([])
const compareForm = reactive({
  beforeRunId: undefined as number | undefined,
  afterRunId: undefined as number | undefined
})
const compareResult = ref<EvalCompareResp | null>(null)
/** 对比默认只列出变差 */
const compareFilter = ref('WORSE')

const onlineLoading = ref(false)
const onlineBuckets = ref<EvalOnlineSummaryBucket[]>([])
const onlineScores = ref<EvalOnlineScoreRow[]>([])
const onlineTotal = ref(0)
const onlineQ = reactive({
  current: 1,
  size: 10,
  grain: 'day',
  range: null as [string, string] | null,
  targetType: '' as string,
  targetIdText: '',
  verdict: '' as string
})
const onlinePromoteOpen = ref(false)
const onlinePromoteSaving = ref(false)
const onlinePromoteForm = reactive({
  scoreId: 0,
  suiteId: undefined as number | undefined,
  caseKey: '',
  title: '',
  note: '',
  inputText: ''
})

const suiteDetailOpen = ref(false)
const suiteDetailTitle = ref('')
const suiteDetailId = ref<number | null>(null)
const suiteCases = ref<EvalCaseRow[]>([])

const runDetailOpen = ref(false)
const runDetailTitle = ref('')
const runDetail = ref<EvalRunRow | null>(null)
const runResults = ref<EvalResultRow[]>([])
const resultLoading = ref(false)
const reportJson = ref<unknown>(null)
const reportText = ref('')
let pollTimer: ReturnType<typeof setInterval> | null = null
/**
 * 页面是否已被 KeepAlive 失活（切到别的菜单页签）。
 * <p>失活时组件不卸载、脚本继续跑，若不看这个标记，任何入口（如迟到的详情回调）
 * 都可能把轮询重新拉起来，切走后又在后台打接口。
 */
let deactivated = false

const suiteCreateOpen = ref(false)
const suiteSaving = ref(false)
const suiteForm = reactive({ suiteKey: '', name: '', description: '' })

const importOpen = ref(false)
const importSaving = ref(false)
const importLoading = ref(false)
/** 打开导入时由套件详情回填；「一键清空」可清空 */
const importText = ref('')
const importSuiteId = ref<number | null>(null)

const runCreateOpen = ref(false)
const runCreating = ref(false)
const runForm = reactive({
  suiteId: undefined as number | undefined,
  targetType: 'AGENT' as string,
  targetId: undefined as number | undefined,
  /** 可选打分模型；undefined / null = 不打分（仅规则门禁） */
  judgeModelInstanceId: undefined as number | undefined,
  /** 同一条用例重复次数；默认 1，不指定时后端也按 1 次 */
  repeatCount: 1,
  executeNow: true
})
const agents = ref<AgentCard[]>([])
const maDefs = ref<MaDefRow[]>([])
const workflows = ref<WorkflowDefRow[]>([])
/** 可打分模型候选：仅启用中的 CHAT 实例（含历史 LLM 旧码归一） */
const judgeOptions = ref<InstanceRow[]>([])
let judgeOptionsLoaded = false

const promoteOpen = ref(false)
const promoteSaving = ref(false)
const promoteForm = reactive({
  suiteId: undefined as number | undefined,
  resultId: 0,
  caseKey: '',
  title: '',
  note: '',
  force: false,
  inputText: '',
  assertionHint: ''
})

const fillOpen = ref(false)
const fillSaving = ref(false)
const fillTitle = ref('补断言')
const fillForm = reactive({
  resultId: 0,
  inputText: '',
  assertionsText: ''
})

/** 执行链路抽屉上下文 */
const traceDrawerOpen = ref(false)
const traceCtx = reactive<{
  traceId: string | null
  sessionId: string | null
  runId: number | null
  resultId: number | null
}>({
  traceId: null,
  sessionId: null,
  runId: null,
  resultId: null
})

/** 加载套件字典（跑批/坏案名称解析） */
async function loadSuiteOptions() {
  const { data } = await pageEvalSuites({ current: 1, size: 100 })
  suiteOptions.value = data.data.records
}

async function ensureSuiteOptions() {
  if (suiteOptions.value.length) return
  await loadSuiteOptions()
}

async function loadSuites() {
  if (!user.hasPerm('eval:suite:view')) return
  suiteLoading.value = true
  try {
    const { data } = await pageEvalSuites({
      current: suiteQ.current,
      size: suiteQ.size,
      keyword: suiteQ.keyword || undefined
    })
    suites.value = data.data.records
    suiteTotal.value = data.data.total
    // 同步字典，便于跑批列拼名称
    suiteOptions.value = mergeSuiteDict(suiteOptions.value, data.data.records)
  } finally {
    suiteLoading.value = false
  }
}

/** 合并套件字典，避免分页结果冲掉其它页已缓存的名称 */
function mergeSuiteDict(prev: EvalSuiteRow[], next: EvalSuiteRow[]) {
  const map = new Map<number, EvalSuiteRow>()
  for (const s of prev) map.set(s.id, s)
  for (const s of next) map.set(s.id, s)
  return Array.from(map.values())
}

/**
 * 套件状态开关的悬浮说明：解释只读样例/无权限为何不可点。
 *
 * @param row 套件行
 * @return 提示文案
 */
function suiteSwitchTip(row: EvalSuiteRow) {
  if (row.readOnly) return '平台内置样例只读，不能启停'
  if (!user.hasPerm('eval:suite:edit')) return '无启停权限'
  return row.enabled === 1 ? '点击停用（停用后不能创建跑批）' : '点击启用'
}

/**
 * 启停套件：复用「更新元数据」接口，只改 enabled，不升版、不改 cases。
 * <p>开关用 `:model-value` 受控；请求失败时本地值保持不变（提示由 request 拦截器统一弹出），
 * 成功后同步列表行与跑批下拉字典，保证「创建跑批」里的可选状态立即生效。
 *
 * @param row   套件行
 * @param value el-switch 的 change 值（布尔或 'true'/'false'）
 */
async function onToggleSuiteEnabled(row: EvalSuiteRow, value: string | number | boolean) {
  const next = value ? 1 : 0
  if (row.enabled === next) return
  suiteTogglingId.value = row.id
  try {
    const { data } = await updateEvalSuite(row.id, {
      name: row.name,
      description: row.description,
      defaultConfig: row.defaultConfig,
      enabled: next
    })
    const saved = data.data.enabled ?? next
    row.enabled = saved
    // 跑批弹窗用的是独立字典数组，这里同步，避免停用后仍可选
    const dict = suiteOptions.value.find((item) => item.id === row.id)
    if (dict) dict.enabled = saved
    ElMessage.success(saved === 1 ? '套件已启用' : '套件已停用')
  } finally {
    suiteTogglingId.value = null
  }
}

async function loadRuns() {
  if (!user.hasPerm('eval:run:view')) return
  runLoading.value = true
  try {
    const { data } = await pageEvalRuns({
      current: runQ.current,
      size: runQ.size,
      status: runQ.status,
      suiteId: runQ.suiteId
    })
    runs.value = data.data.records
    runTotal.value = data.data.total
  } finally {
    runLoading.value = false
  }
}

async function loadBad() {
  if (!user.hasPerm('eval:run:view')) return
  badLoading.value = true
  try {
    const { data } = await pageEvalBadCases({
      current: badQ.current,
      size: badQ.size,
      kind: badQ.kind,
      includeError: badQ.includeError || undefined
    })
    badCases.value = data.data.records
    badTotal.value = data.data.total
  } finally {
    badLoading.value = false
  }
}

function onTabChange(name: string | number) {
  if (name === 'suites') loadSuites()
  if (name === 'runs') {
    void loadSuiteOptions()
    void ensureAgents()
    void ensureMaDefs()
    void ensureWorkflows()
    void ensureJudgeOptions()
    loadRuns()
  }
  if (name === 'bad') {
    void loadSuiteOptions()
    loadBad()
  }
  if (name === 'compare') {
    void loadSuiteOptions()
    void ensureAgents()
    void ensureMaDefs()
    void ensureWorkflows()
    void loadCompareRuns()
  }
  if (name === 'online') {
    void loadSuiteOptions()
    void ensureAgents()
    void ensureMaDefs()
    void ensureWorkflows()
    void loadOnline()
  }
}

/** 切换坏案筛选后从第一页重查 */
function onBadKindChange() {
  badQ.current = 1
  void loadBad()
}

async function openSuiteDetail(row: EvalSuiteRow) {
  const { data } = await getEvalSuite(row.id)
  suiteDetailId.value = row.id
  suiteDetailTitle.value = `${data.data.name} · v${data.data.currentVersion}`
  suiteCases.value = data.data.cases || []
  suiteDetailOpen.value = true
}

/** 详情仍打开且是同一套件时，刷新 cases */
async function refreshSuiteDetailIfOpen(suiteId: number) {
  if (!suiteDetailOpen.value || suiteDetailId.value !== suiteId) return
  const { data } = await getEvalSuite(suiteId)
  suiteDetailTitle.value = `${data.data.name} · v${data.data.currentVersion}`
  suiteCases.value = data.data.cases || []
}

function openSuiteCreate() {
  resetSuiteForm()
  suiteCreateOpen.value = true
}

/** 新建弹窗打开时清空上次填写 */
function resetSuiteForm() {
  suiteForm.suiteKey = ''
  suiteForm.name = ''
  suiteForm.description = ''
}

async function onCreateSuite() {
  if (!suiteForm.suiteKey || !suiteForm.name) {
    ElMessage.warning('请填写键与名称')
    return
  }
  // 与后端 EvalSpecs.checkSuiteKeyPattern 对齐，提前拦非法字符
  if (!/^[A-Za-z0-9._-]+$/.test(suiteForm.suiteKey.trim())) {
    ElMessage.warning('键只能包含字母、数字、点、下划线和中划线')
    return
  }
  suiteSaving.value = true
  try {
    await createEvalSuite({
      suiteKey: suiteForm.suiteKey.trim(),
      name: suiteForm.name.trim(),
      description: suiteForm.description || undefined,
      cases: [
        {
          caseKey: 'c0',
          title: '占位用例',
          input: { message: '请改写为真实用例' },
          enabled: 1,
          sortOrder: 0
        }
      ]
    })
    ElMessage.success('已创建')
    suiteCreateOpen.value = false
    await loadSuites()
  } finally {
    suiteSaving.value = false
  }
}

/**
 * 打开导入：拉取当前套件详情，序列化为可再导入的 EvalSuiteSpec JSON 回显。
 * 无历史草稿时也必须有「原 JSON」；拉失败则空编辑器并 toast。
 */
async function openImport(row: EvalSuiteRow) {
  importSuiteId.value = row.id
  importText.value = ''
  importOpen.value = true
  importLoading.value = true
  try {
    const { data } = await getEvalSuite(row.id)
    importText.value = stringifySuiteSpec(data.data)
  } catch {
    importText.value = ''
    ElMessage.error('加载套件 JSON 失败')
  } finally {
    importLoading.value = false
  }
}

/**
 * 将详情转为导入契约形态（snake_case，对齐样例 / EvalSuiteSpec）。
 */
function stringifySuiteSpec(detail: EvalSuiteDetail): string {
  const spec = {
    suite_key: detail.suiteKey,
    name: detail.name,
    description: detail.description || undefined,
    default_config: detail.defaultConfig ?? undefined,
    cases: (detail.cases || []).map((c) => ({
      case_key: c.caseKey,
      title: c.title,
      target_type: c.targetType || 'AGENT',
      tags: c.tags?.length ? c.tags : undefined,
      enabled: c.enabled,
      sort_order: c.sortOrder,
      input: c.input ?? undefined,
      expect: c.expect ?? undefined,
      assertions: c.assertions ?? undefined,
      scoring: c.scoring ?? undefined
    }))
  }
  return JSON.stringify(spec, null, 2)
}

function clearImportText() {
  if (!importText.value) return
  importText.value = ''
}

async function onImportJson() {
  if (!importSuiteId.value) return
  let body: unknown
  try {
    body = parseImportJsonText(importText.value)
  } catch (err) {
    // 真·非法 JSON 才报格式；字段问题交给后端中文业务错
    const tip = err instanceof Error && err.message ? err.message : 'JSON 格式不正确'
    ElMessage.error(tip)
    return
  }
  importSaving.value = true
  try {
    const suiteId = importSuiteId.value
    const { data } = await importEvalSuite(suiteId, body)
    ElMessage.success(`已升至 v${data.data.currentVersion}`)
    importOpen.value = false
    await loadSuites()
    await refreshSuiteDetailIfOpen(suiteId)
  } finally {
    importSaving.value = false
  }
}

/**
 * 导入文本预处理 + JSON.parse。
 * 剥 BOM / markdown 代码围栏；禁止把整段当字符串二次包一层提交。
 */
function parseImportJsonText(raw: string): unknown {
  let text = (raw || '').replace(/^\uFEFF/, '').trim()
  if (!text) {
    throw new Error('套件 JSON 不能为空')
  }
  // 用户从 Chat/文档复制时常带 ```json ... ```
  const fence = text.match(/^```(?:json)?\s*([\s\S]*?)\s*```$/i)
  if (fence) {
    text = fence[1].trim()
  }
  try {
    return JSON.parse(text)
  } catch {
    throw new Error('JSON 格式不正确：无法解析，请检查是否截断或含非法字符')
  }
}

async function ensureAgents() {
  if (agents.value.length) return
  const { data } = await pageAgents({ current: 1, size: 100 })
  agents.value = data.data.records
}

/** 方案字典；无权限或失败时留空，不挡建跑弹窗 */
async function ensureMaDefs() {
  if (maDefs.value.length) return
  try {
    const { data } = await pageMaDefs({ current: 1, size: 100 })
    maDefs.value = data.data?.records || []
  } catch {
    maDefs.value = []
  }
}

/** 工作流字典；无权限或失败时留空 */
async function ensureWorkflows() {
  if (workflows.value.length) return
  try {
    const { data } = await pageWorkflowDefs({ current: 1, size: 100 })
    workflows.value = data.data?.records || []
  } catch {
    workflows.value = []
  }
}

/**
 * 拉取可打分模型：复用现网实例分页 API，只要启用中的 CHAT 实例。
 * 无 model:instance:list 权限或接口失败时降级为空列表（仍可建「不打分」跑批）。
 */
async function loadJudgeOptions() {
  if (!user.hasPerm('model:instance:list')) {
    judgeOptions.value = []
    return
  }
  try {
    const { data } = await pageInstances({ current: 1, size: 100, capability: 'CHAT' })
    judgeOptions.value = (data.data?.records || []).filter(
      (item) => item.status === 1 && normalizeCapability(item.capability) === 'CHAT'
    )
  } catch {
    judgeOptions.value = []
  }
}

/** 首次打开弹窗时加载打分模型；已加载则复用，避免每次重复请求 */
async function ensureJudgeOptions() {
  if (judgeOptionsLoaded) return
  await loadJudgeOptions()
  judgeOptionsLoaded = true
}

async function openRunCreate() {
  await ensureSuiteOptions()
  await ensureAgents()
  await ensureMaDefs()
  await ensureWorkflows()
  await ensureJudgeOptions()
  resetRunForm()
  runCreateOpen.value = true
}

/** 每次打开创建跑批弹窗都重置，避免 destroy-on-close 仍残留父级 reactive */
function resetRunForm() {
  runForm.suiteId = undefined
  runForm.targetType = 'AGENT'
  runForm.targetId = undefined
  runForm.judgeModelInstanceId = undefined
  runForm.repeatCount = 1
  runForm.executeNow = true
}

/** 切换被测对象类型后清空已选对象，避免把 Agent id 误当成方案 id */
function onRunTargetTypeChange() {
  runForm.targetId = undefined
}

async function onCreateRun() {
  if (!runForm.suiteId || !runForm.targetId) {
    ElMessage.warning('请选择套件与被测对象')
    return
  }
  // 关弹窗前先记下是否立即执行，避免关窗/重置导致漏刷或漏跑
  const shouldExecute = runForm.executeNow && user.hasPerm('eval:run:trigger')
  runCreating.value = true
  try {
    const { data } = await createEvalRun({
      suiteId: runForm.suiteId,
      targetType: runForm.targetType,
      targetId: runForm.targetId,
      agentId: runForm.targetType === 'AGENT' ? runForm.targetId : undefined,
      // 不选 = 显式 null：后端按「本 run 关闭打分」处理，不会回落全局默认模型
      judgeModelInstanceId: runForm.judgeModelInstanceId ?? null,
      // 默认 1：不改次数就和现在一样只运行一次
      repeatCount: runForm.repeatCount && runForm.repeatCount > 0 ? runForm.repeatCount : 1
    })
    ElMessage.success(
      `已建跑批 #${data.data.id}（${runForm.judgeModelInstanceId ? '含软评分' : '仅规则门禁'}）`
    )
    runCreateOpen.value = false
    // 创建后立刻刷列表（勿等 execute 结束，否则长时间无新行）
    await loadRuns()
    if (shouldExecute) {
      await onExecute(data.data)
    }
  } finally {
    runCreating.value = false
  }
}

async function onExecute(row: EvalRunRow) {
  executingId.value = row.id
  try {
    const { data } = await executeEvalRun(row.id)
    ElMessage.success(`执行结束：${data.data.status}`)
    if (runDetailOpen.value && runDetail.value?.id === row.id) {
      await openRunDetail(data.data)
    }
  } catch {
    // 错误提示由 request 拦截器统一弹出；这里只负责收尾，不重复提示
  } finally {
    // 关键：转圈结束（成功 / 业务失败 / 前端超时）都要刷新列表。
    // 否则该行还停在旧快照 PENDING，会重新露出可点的「执行」按钮，与后端真实状态不一致。
    executingId.value = null
    await loadRuns()
  }
}

async function onCancel(row: EvalRunRow) {
  await ElMessageBox.confirm(`确认取消跑批 #${row.id}？`, '取消跑批')
  const { data } = await cancelEvalRun(row.id)
  ElMessage.success(`已收尾为 ${data.data.status}`)
  await loadRuns()
}

/**
 * 打开跑批详情抽屉。
 *
 * <p>顺序刻意是「先开抽屉、后补数据」：套件 / Agent 字典只用于把 id 翻成名字，
 * 取不到（无权限、弱网、接口报错）也绝不能挡住看详情——早先字典 await 在开抽屉之前，
 * 一旦字典请求抛错，点「详情」就毫无反应，表现得像按钮坏了。
 *
 * @param row 跑批行
 */
async function openRunDetail(row: EvalRunRow) {
  runDetailTitle.value = buildRunDetailTitle(row)
  runDetailOpen.value = true
  // 字典是尽力而为：标题先退化成 #id，取到后再刷一次标题
  await Promise.all([
    ensureSuiteOptions().catch(() => undefined),
    ensureAgents().catch(() => undefined),
    ensureMaDefs().catch(() => undefined),
    ensureWorkflows().catch(() => undefined)
  ])
  runDetailTitle.value = buildRunDetailTitle(row)
  try {
    await refreshRunDetail(row.id)
  } catch {
    // 首次拉取失败：提示已由 request 拦截器弹出；此时不起轮询，
    // 否则每 2s 重复打同一个失败请求，把控制台刷满
    return
  }
  startPoll(row.id)
}

/** 可读标题：跑批 #id · 套件名 · 被测对象 */
function buildRunDetailTitle(row: EvalRunRow) {
  const suite = suitePrimary(row)
  return `跑批 #${row.id} · ${suite} · ${targetPrimary(row)}`
}

async function refreshRunDetail(id: number) {
  resultLoading.value = true
  try {
    const [runRes, resultRes] = await Promise.all([
      getEvalRun(id),
      pageEvalRunResults(id, { current: 1, size: 100 })
    ])
    const detail = runRes.data.data
    // 后端返回空（已被删 / 权限收窄）时给空态并停表：直接读 status 会抛 TypeError，
    // 整个抽屉连同后续轮询一起崩掉，看起来就是「详情打不开」
    if (!detail) {
      runDetail.value = null
      runResults.value = []
      reportJson.value = null
      reportText.value = ''
      stopPoll()
      return
    }
    runDetail.value = detail
    runResults.value = resultRes.data?.data?.records ?? []
    runDetailTitle.value = buildRunDetailTitle(detail)
    if (detail.report) {
      reportJson.value = detail.report
      reportText.value = JSON.stringify(detail.report, null, 2)
    } else {
      reportJson.value = null
      reportText.value = ''
    }
    if (detail.status && !isTerminal(detail.status)) {
      // keep polling
    } else {
      stopPoll()
    }
  } finally {
    resultLoading.value = false
  }
}

/**
 * 手动刷新报告 JSON。
 * <p>报告未生成时后端返回业务错「报告尚未生成」，提示由 request 拦截器统一弹出；
 * 这里<b>不再</b>二次 toast，否则点一次会连出两个弹窗。
 */
async function loadReport() {
  if (!runDetail.value) return
  try {
    const { data } = await getEvalReport(runDetail.value.id)
    reportJson.value = data.data
    reportText.value = JSON.stringify(data.data, null, 2)
  } catch {
    // 失败提示已由拦截器给出，此处只保留失败即不覆盖现有报告的语义
  }
}

/** 复制详情区报告 JSON */
function copyReport() {
  if (!reportText.value) {
    ElMessage.warning('暂无报告可复制')
    return
  }
  void navigator.clipboard.writeText(reportText.value).then(
    () => ElMessage.success('报告已复制'),
    () => ElMessage.error('复制失败')
  )
}

function startPoll(id: number) {
  stopPoll()
  // 已失活（切到别的菜单）：此时不挂表，等 onActivated 按需恢复，避免后台白打请求
  if (deactivated) {
    return
  }
  pollTimer = setInterval(() => {
    if (!runDetail.value || isTerminal(runDetail.value.status)) {
      stopPoll()
      return
    }
    void refreshRunDetail(id)
  }, 2000)
}

function stopPoll() {
  if (pollTimer != null) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

function openPromote(row: EvalBadCaseRow) {
  promoteForm.resultId = row.resultId
  promoteForm.caseKey = `bc-${row.caseKey}-${row.resultId}`
  promoteForm.title = `坏案回流：${row.caseKey}`
  promoteForm.note = ''
  promoteForm.force = row.verdict === 'ERROR'
  promoteForm.suiteId = row.suiteId
  promoteForm.inputText = jsonPreview(row.input)
  promoteForm.assertionHint = row.verdict === 'PENDING_ASSERT' ? '待补断言' : '已有规则检查'
  promoteOpen.value = true
}

/**
 * 打开补断言：展示原始输入；保存前该行仍是待补断言。
 *
 * @param row 坏案行
 */
function openFillAssert(row: EvalBadCaseRow) {
  fillForm.resultId = row.resultId
  fillForm.inputText = jsonPreview(row.input)
  fillForm.assertionsText = ''
  fillTitle.value = `补断言 · ${row.title || row.caseKey}`
  fillOpen.value = true
}

/**
 * 保存断言并升版。保存成功后旧结果仍保持待补断言，需重新跑批才会按新检查判定。
 */
async function onFillAssert() {
  let assertions: unknown
  try {
    assertions = JSON.parse(fillForm.assertionsText)
  } catch {
    ElMessage.warning('断言必须是 JSON 数组')
    return
  }
  if (!Array.isArray(assertions) || assertions.length === 0) {
    ElMessage.warning('请至少写一条断言')
    return
  }
  fillSaving.value = true
  try {
    const { data } = await fillEvalAssertions({ resultId: fillForm.resultId, assertions })
    ElMessage.success(`已写入套件，新版本 v${data.data.currentVersion}。保存前这条仍是待补断言。`)
    fillOpen.value = false
    await loadBad()
  } finally {
    fillSaving.value = false
  }
}

async function onPromote() {
  if (!promoteForm.suiteId) {
    ElMessage.warning('请选择目标套件')
    return
  }
  promoteSaving.value = true
  try {
    const { data } = await promoteFromResult(promoteForm.suiteId, {
      resultId: promoteForm.resultId,
      caseKey: promoteForm.caseKey || undefined,
      title: promoteForm.title || undefined,
      note: promoteForm.note || undefined,
      force: promoteForm.force || undefined
    })
    ElMessage.success(`已写入套件，新版本 v${data.data.currentVersion}`)
    promoteOpen.value = false
  } finally {
    promoteSaving.value = false
  }
}

/**
 * 打开执行链路右拉；无 traceId 则 toast，不跳转全页。
 */
function openTraceDrawer(row: {
  traceId?: string | null
  sessionId?: string | null
  runId?: number
  resultId?: number
  id?: number
}) {
  if (!row.traceId) {
    ElMessage.warning('无追踪数据')
    return
  }
  traceCtx.traceId = row.traceId
  traceCtx.sessionId = row.sessionId ?? null
  traceCtx.runId = row.runId ?? runDetail.value?.id ?? null
  traceCtx.resultId = row.resultId ?? row.id ?? null
  traceDrawerOpen.value = true
}

/**
 * 套件主文案：优先 name，其次 suiteKey，最后 #id。
 * FE 字典来自 pageEvalSuites；本刀未改 BE。
 */
function suitePrimary(row: { suiteId?: number | null; suiteVersion?: number | null }) {
  if (row.suiteId == null) return '—'
  const s = suiteOptions.value.find((x) => x.id === row.suiteId)
  if (s?.name) return s.name
  if (s?.suiteKey) return s.suiteKey
  return `套件 #${row.suiteId}`
}

function suiteTooltip(row: EvalRunRow) {
  const s = suiteOptions.value.find((x) => x.id === row.suiteId)
  const key = s?.suiteKey ? `key=${s.suiteKey}` : ''
  return `suiteId=${row.suiteId}${key ? ' · ' + key : ''} · v${row.suiteVersion}`
}

/** 被测对象主键：优先 targetId，旧行回落 agentId */
function targetIdOf(row: { targetId?: number | null; agentId?: number | null }) {
  return row.targetId ?? row.agentId ?? null
}

/** 被测对象类型中文名 */
function targetTypeLabel(type?: string | null) {
  const t = (type || 'AGENT').toUpperCase()
  if (t === 'MA') return '方案'
  if (t === 'WORKFLOW') return '工作流'
  return 'Agent'
}

/**
 * 被测对象主文案：类型 · 名称。
 *
 * @param row 跑批或对比行
 */
function targetPrimary(row: { targetType?: string | null; targetId?: number | null; agentId?: number | null }) {
  const type = targetTypeLabel(row.targetType)
  const id = targetIdOf(row)
  if (id == null) return type
  if ((row.targetType || 'AGENT').toUpperCase() === 'MA') {
    const ma = maDefs.value.find((x) => x.id === id)
    return `${type} · ${ma?.name || `#${id}`}`
  }
  if ((row.targetType || '').toUpperCase() === 'WORKFLOW') {
    const wf = workflows.value.find((x) => x.id === id)
    return `${type} · ${wf?.name || `#${id}`}`
  }
  const a = agents.value.find((x) => x.id === id)
  return `${type} · ${a?.name || `#${id}`}`
}

function targetTooltip(row: EvalRunRow) {
  return `${targetTypeLabel(row.targetType)} ID: ${targetIdOf(row) ?? '—'}`
}

/** 判定中文；待补断言不得显示成通过 */
function verdictLabel(verdict?: string | null) {
  if (!verdict) return '未判定'
  if (verdict === 'PENDING_ASSERT') return '待补断言'
  if (verdict === 'PASS') return '通过'
  if (verdict === 'FAIL') return '失败'
  if (verdict === 'ERROR') return '出错'
  if (verdict === 'SKIPPED') return '跳过'
  if (verdict === 'ALWAYS_PASS') return '每次都过'
  if (verdict === 'PARTIAL_PASS') return '部分通过'
  if (verdict === 'NEVER_PASS') return '每次都不过'
  return verdict
}

/**
 * 用例汇总：重复多次时显示每次都过 / 部分通过 / 每次都不过。
 * 没有断言仍显示待补断言，不能写成每次都过。单次运行保持原来的通过/失败。
 */
function caseSummaryLabel(row: EvalResultRow) {
  if (row.verdict === 'PENDING_ASSERT' || row.repeatSummary === 'PENDING_ASSERT') return '待补断言'
  const repeats = repeatsOf(row)
  if (repeats.length > 1) {
    if (row.repeatSummary === 'ALWAYS_PASS') return '每次都过'
    if (row.repeatSummary === 'PARTIAL_PASS') return '部分通过'
    if (row.repeatSummary === 'NEVER_PASS') return '每次都不过'
  }
  return verdictLabel(row.verdict)
}

/** 每一次重复挂在该用例下，不拆成平级行 */
function repeatsOf(row: EvalResultRow): Array<{
  index: number
  verdict?: string
  input?: EvalJson
  actual?: string
  sessionId?: string
  traceId?: string
}> {
  const raw = row.repeats
  if (!Array.isArray(raw) || raw.length === 0) return []
  return raw.map((one, i) => {
    const item = (one && typeof one === 'object' ? one : {}) as Record<string, unknown>
    return {
      index: typeof item.repeat_index === 'number' ? item.repeat_index : i + 1,
      verdict: typeof item.verdict === 'string' ? item.verdict : undefined,
      input: (item.input as EvalJson) ?? undefined,
      actual: typeof item.actual === 'string' ? item.actual : undefined,
      sessionId: typeof item.session_id === 'string' ? item.session_id : undefined,
      traceId: typeof item.trace_id === 'string' ? item.trace_id : undefined
    }
  })
}

function verdictTagType(verdict?: string | null): 'success' | 'warning' | 'info' | 'danger' {
  if (verdict === 'PASS') return 'success'
  if (verdict === 'PENDING_ASSERT') return 'warning'
  if (verdict === 'FAIL' || verdict === 'ERROR') return 'danger'
  return 'info'
}

function rulePassedText(row: EvalResultRow) {
  if (row.verdict === 'PENDING_ASSERT') return '待补断言'
  if (row.rulePassed == null) return '—'
  return row.rulePassed === 1 ? '通过' : '失败'
}

/** 多轮挂在该用例下，不拆成平级行 */
function turnsOf(row: EvalResultRow): Array<{
  index: number
  status?: string
  verdict?: string
  ruleSummary?: string
  finalAnswer?: string
  sessionId?: string
  traceId?: string
}> {
  const artifact = row.artifactSummary
  if (!artifact || typeof artifact !== 'object' || Array.isArray(artifact)) return []
  const turns = (artifact as { turns?: unknown }).turns
  if (!Array.isArray(turns) || turns.length <= 1) return []
  return turns.map((one, i) => {
    const t = (one && typeof one === 'object' ? one : {}) as Record<string, unknown>
    return {
      index: typeof t.index === 'number' ? t.index : i + 1,
      status: typeof t.status === 'string' ? t.status : undefined,
      verdict: typeof t.verdict === 'string' ? t.verdict : undefined,
      ruleSummary: typeof t.ruleSummary === 'string' ? t.ruleSummary : undefined,
      finalAnswer: typeof t.finalAnswer === 'string' ? t.finalAnswer : typeof t.final_answer === 'string' ? t.final_answer : undefined,
      sessionId: typeof t.sessionId === 'string' ? t.sessionId : typeof t.session_id === 'string' ? t.session_id : undefined,
      traceId: typeof t.traceId === 'string' ? t.traceId : typeof t.trace_id === 'string' ? t.trace_id : undefined
    }
  })
}

/**
 * 工作流产物：节点、终态、输出、文件。没有 workflow_run_id 时不当成工作流结果。
 */
function workflowArtifactOf(row: EvalResultRow): {
  reachedTerminal: boolean
  finalAnswer: string
  nodesText: string
  filesText: string
  workflowRunId: string
} | null {
  const artifact = row.artifactSummary
  if (!artifact || typeof artifact !== 'object' || Array.isArray(artifact)) return null
  const raw = artifact as Record<string, unknown>
  const runId = raw.workflow_run_id ?? raw.workflowRunId
  if (runId == null || runId === '') return null
  const nodes = Array.isArray(raw.nodes) ? raw.nodes : []
  const files = Array.isArray(raw.files) ? raw.files : []
  const nodesText = nodes
    .map((one) => {
      const n = (one && typeof one === 'object' ? one : {}) as Record<string, unknown>
      const name = typeof n.nodeCode === 'string' ? n.nodeCode : typeof n.node_code === 'string' ? n.node_code : n.nodeId
      const status = typeof n.status === 'string' ? n.status : ''
      return `${name || '?'}${status ? '(' + status + ')' : ''}`
    })
    .join(' → ')
  const filesText = files
    .map((one) => {
      const f = (one && typeof one === 'object' ? one : {}) as Record<string, unknown>
      return typeof f.name === 'string' ? f.name : typeof f.path === 'string' ? f.path : ''
    })
    .filter(Boolean)
    .join('、')
  const reached = raw.reached_terminal ?? raw.reachedTerminal
  const answer = typeof raw.final_answer === 'string' ? raw.final_answer : typeof raw.finalAnswer === 'string' ? raw.finalAnswer : ''
  return {
    reachedTerminal: reached === true,
    finalAnswer: answer,
    nodesText,
    filesText,
    workflowRunId: String(runId)
  }
}

function inputPreview(input: EvalJson | undefined) {
  if (!input || typeof input !== 'object' || Array.isArray(input)) return jsonPreview(input)
  const message = (input as { message?: unknown }).message
  if (typeof message === 'string' && message) return message
  return jsonPreview(input)
}

/**
 * 套件用例是否还缺断言。没有断言时显示「待补断言」，不得显示成通过。
 *
 * @param row 用例行
 * @return 断言状态文案
 */
function caseAssertLabel(row: EvalCaseRow) {
  const assertions = row.assertions
  if (assertions == null) return '待补断言'
  if (Array.isArray(assertions) && assertions.length === 0) return '待补断言'
  return '已有规则检查'
}

/**
 * 失败原因分布文案。
 *
 * @param reasons 原因 → 次数
 * @return 展示文本
 */
function failReasonText(reasons?: Record<string, number>) {
  if (!reasons) return '—'
  const keys = Object.keys(reasons)
  if (keys.length === 0) return '—'
  return keys.map((key) => `${key} ×${reasons[key]}`).join('；')
}

/**
 * 平均值展示。没有记录时显示破折号，不编造 0。
 *
 * @param value 平均值
 * @param unit  单位，可空
 * @return 展示文本
 */
function avgText(value?: number | null, unit?: string) {
  if (value == null) return '—'
  const text = Number.isInteger(value) ? String(value) : value.toFixed(1)
  return unit ? `${text}${unit}` : text
}

/**
 * 解析线上筛选里的对象 ID。空或非法时不带这个条件。
 *
 * @return 对象主键；无法解析时 undefined
 */
function onlineTargetId() {
  const raw = onlineQ.targetIdText.trim()
  if (!raw) return undefined
  const id = Number(raw)
  return Number.isFinite(id) ? id : undefined
}

/**
 * 拉取线上汇总和打分列表。数字只来自已留下的打分记录。
 */
async function loadOnline() {
  if (!user.hasPerm('eval:run:view')) return
  onlineLoading.value = true
  try {
    const targetId = onlineTargetId()
    const from = onlineQ.range?.[0]
    const to = onlineQ.range?.[1]
    const { data } = await summarizeEvalOnline({
      grain: onlineQ.grain,
      from,
      to,
      targetType: onlineQ.targetType || undefined,
      targetId
    })
    onlineBuckets.value = data.data.buckets || []
    await loadOnlineScores()
  } finally {
    onlineLoading.value = false
  }
}

/**
 * 分页列出线上打分。
 */
async function loadOnlineScores() {
  if (!user.hasPerm('eval:run:view')) return
  const { data } = await pageEvalOnlineScores({
    current: onlineQ.current,
    size: onlineQ.size,
    targetType: onlineQ.targetType || undefined,
    targetId: onlineTargetId(),
    verdict: onlineQ.verdict || undefined
  })
  onlineScores.value = data.data.records
  onlineTotal.value = data.data.total
}

/**
 * 翻页时只重拉打分列表，汇总数字保持当前筛选结果。
 */
async function reloadOnlineScores() {
  onlineLoading.value = true
  try {
    await loadOnlineScores()
  } finally {
    onlineLoading.value = false
  }
}

/**
 * 打开线上失败回流。展示原始输入；写入后仍是待补断言。
 *
 * @param row 线上打分行
 */
function openOnlinePromote(row: EvalOnlineScoreRow) {
  onlinePromoteForm.scoreId = row.id
  onlinePromoteForm.suiteId = undefined
  onlinePromoteForm.caseKey = ''
  onlinePromoteForm.title = ''
  onlinePromoteForm.note = ''
  onlinePromoteForm.inputText = jsonPreview(row.input)
  onlinePromoteOpen.value = true
}

/**
 * 把线上失败的一轮写入套件。不写断言。
 */
async function onOnlinePromote() {
  if (!onlinePromoteForm.suiteId) {
    ElMessage.warning('请选择目标套件')
    return
  }
  onlinePromoteSaving.value = true
  try {
    const { data } = await promoteEvalOnline(onlinePromoteForm.scoreId, {
      suiteId: onlinePromoteForm.suiteId,
      caseKey: onlinePromoteForm.caseKey || undefined,
      title: onlinePromoteForm.title || undefined,
      note: onlinePromoteForm.note || undefined
    })
    ElMessage.success(`已写入套件，新版本 v${data.data.currentVersion}。这条仍是待补断言。`)
    onlinePromoteOpen.value = false
  } finally {
    onlinePromoteSaving.value = false
  }
}

function jsonPreview(value: EvalJson | undefined) {
  if (value == null) return '—'
  if (typeof value === 'string') return value
  try {
    return JSON.stringify(value)
  } catch {
    return '—'
  }
}

function compareRunLabel(row: EvalRunRow) {
  return `跑批 #${row.id} · ${targetPrimary(row)}`
}

function changeLabel(change?: string) {
  if (change === 'WORSE') return '变差'
  if (change === 'FIXED') return '修复'
  if (change === 'ERROR') return '出错'
  return '不变'
}

function changeTagType(change?: string): 'success' | 'warning' | 'info' | 'danger' {
  if (change === 'WORSE' || change === 'ERROR') return 'danger'
  if (change === 'FIXED') return 'success'
  return 'info'
}

/** 对比候选：拉最近跑批，页面自己选改前改后 */
async function loadCompareRuns() {
  if (!user.hasPerm('eval:run:view')) return
  const { data } = await pageEvalRuns({ current: 1, size: 100 })
  compareRunOptions.value = data.data.records
}

/**
 * 发起对比。对象不同或套件版本不同时后端 comparable=false，页面展示原因。
 */
async function onCompare() {
  if (!compareForm.beforeRunId || !compareForm.afterRunId) {
    ElMessage.warning('请选择改前跑批和改后跑批')
    return
  }
  compareLoading.value = true
  try {
    const { data } = await compareEvalRuns(compareForm.beforeRunId, compareForm.afterRunId)
    compareResult.value = data.data
    compareFilter.value = 'WORSE'
  } finally {
    compareLoading.value = false
  }
}

/**
 * 打分模型文案：字典名优先；未选显示「不打分」；历史行/已删实例回落 #id。
 *
 * @param row 跑批行（或详情行）
 * @return 展示文本
 */
function judgeModelLabel(row?: { judgeModelInstanceId?: number | null } | null) {
  const id = row?.judgeModelInstanceId
  if (!id) return '不打分'
  const m = judgeOptions.value.find((x) => x.id === id)
  if (m?.displayName) return m.displayName
  return `模型 #${id}`
}

/**
 * 打分模型悬浮说明：把 id 与「不影响门禁」写在 tooltip 上。
 *
 * @param row 跑批行
 * @return 提示文本
 */
function judgeModelTooltip(row: EvalRunRow) {
  if (!row.judgeModelInstanceId) {
    return '未选打分模型：仅规则门禁，OpenJudge 关闭（DISABLED）'
  }
  return `judgeModelInstanceId=${row.judgeModelInstanceId} · 软评分，不改 gate_passed`
}

function passRate(row: EvalRunRow) {
  const p = row.passed ?? 0
  const f = row.failed ?? 0
  const den = p + f
  if (den <= 0) return `${p}/${row.totalCases ?? 0}`
  return `${p}/${den} (${Math.round((p / den) * 100)}%)`
}

function canCancel(status: string) {
  return status === 'PENDING' || status === 'RUNNING' || status === 'CANCELING'
}

function isTerminal(status: string) {
  return status === 'SUCCEEDED' || status === 'FAILED' || status === 'PARTIAL'
}

/**
 * 状态 Tag 色：成功绿、失败红、运行蓝/橙、取消灰、错误深红；对齐 obs/billing 语义。
 */
function statusTagType(status: string): 'success' | 'warning' | 'info' | 'danger' {
  const s = (status || '').toUpperCase()
  // 成功绿；失败/错误红；运行/排队橙；取消灰（info）
  if (s === 'SUCCEEDED' || s === 'SUCCESS' || s === 'COMPLETED' || s === 'OK') return 'success'
  if (s === 'FAILED' || s === 'FAIL' || s === 'PARTIAL' || s === 'ERROR') return 'danger'
  if (s === 'RUNNING' || s === 'PENDING' || s === 'CANCELING') return 'warning'
  if (s === 'CANCELLED' || s === 'CANCELED') return 'info'
  return 'info'
}

function statusTip(row: EvalRunRow) {
  return `pass=${row.passed ?? 0} fail=${row.failed ?? 0} err=${row.errored ?? 0} skip=${row.skipped ?? 0}`
}

function gateText(v?: number | null) {
  if (v == null) return '—'
  return v === 1 ? '通过' : '未过'
}

function ojStatusText(s?: string | null) {
  if (!s || s === 'DISABLED') return '未启用'
  if (s === 'SKIPPED') return '跳过'
  if (s === 'ERROR') return 'Judge错误'
  if (s === 'OK') return 'OK'
  return s
}

function ojLabel(row: EvalBadCaseRow) {
  const st = ojStatusText(row.openjudgeStatus)
  const scores = row.scores as { openjudge?: { score?: number } } | null
  const score = scores?.openjudge?.score
  return score != null ? `${st} ${score}` : st
}

/**
 * 详情表「分数」列：取 scores.openjudge.score。
 *
 * <p>为什么必须做空判断：分数不是必然存在的。
 * <ul>
 *   <li>该 case 试跑失败 / 出错时后端直接把 scores 置空（scores = null）；</li>
 *   <li>本跑批未选打分模型，或 Judge 被跳过 / 报错时，只有 scores.rule，没有 openjudge 节点；</li>
 *   <li>执行中尚未落评分。 </li>
 * </ul>
 * 早先这里直接写 {@code row.scores.openjudge.score}，一旦有任一失败行，
 * 表格渲染就会抛 TypeError，把整个详情抽屉打成空白（表现为「详情打不开」）。
 *
 * @param row 结果行
 * @return 分数文本；缺失统一显示 —，不显示 0（0 分与「没打分」是两件事）
 */
function ojScoreOf(row: EvalResultRow) {
  const scores = row.scores as { openjudge?: { score?: number | null } } | null | undefined
  const score = scores?.openjudge?.score
  return score == null ? '—' : String(score)
}

function ruleFailSummary(details: unknown) {
  if (!Array.isArray(details)) return '—'
  const fail = details.find((d) => d && typeof d === 'object' && (d as { ok?: boolean }).ok === false) as
    | { type?: string; message?: string }
    | undefined
  if (!fail) return '—'
  return `${fail.type || '?'}: ${fail.message || ''}`
}

function finalAnswerOf(artifact: unknown) {
  if (!artifact || typeof artifact !== 'object') return '—'
  const a = (artifact as { final_answer?: string }).final_answer
  return a || '—'
}

onBeforeUnmount(() => stopPoll())

/**
 * KeepAlive 失活：本页 cacheName=EvalConsole（router meta），被缓存后组件**不卸载**，
 * 只用 onBeforeUnmount 收尾会导致切走菜单仍在每 2s 打一次跑批详情接口。
 * 因此失活必须停表；页面状态（详情 / 结果 / 报告）保留，回来看还是原样。
 */
onDeactivated(() => {
  deactivated = true
  stopPoll()
})

/**
 * KeepAlive 恢复：只在「详情抽屉还开着 + 该跑批仍未终态」时恢复轮询。
 * <p>离开期间后端可能已经把跑批跑完，所以先补一次详情再起表，避免回来看到陈旧状态；
 * 首次挂载也会触发一次 activated，此时抽屉未打开，天然是空操作。
 */
onActivated(() => {
  deactivated = false
  const detail = runDetail.value
  if (!runDetailOpen.value || !detail || !detail.status) {
    return
  }
  const id = detail.id
  // 先补一次详情：离开期间后端可能已把跑批跑完，回来不该还停在旧状态
  refreshRunDetail(id)
    .then(() => {
      const fresh = runDetail.value
      // 只在「补完之后仍未终态」时才恢复轮询；已收尾的保持静止，不空转
      if (fresh && fresh.status && !isTerminal(fresh.status)) {
        startPoll(id)
      }
    })
    .catch(() => {
      // 补取失败：提示已由 request 拦截器给出；此时不起轮询，
      // 否则会每 2s 重复打同一个失败请求，把控制台刷满
    })
})

const runTargetOptions = computed(() => {
  if (runForm.targetType === 'MA') {
    return maDefs.value.map((one) => ({ id: one.id, name: one.name }))
  }
  if (runForm.targetType === 'WORKFLOW') {
    return workflows.value.map((one) => ({ id: one.id, name: one.name }))
  }
  return agents.value.map((one) => ({ id: one.id, name: one.name }))
})

const filteredCompareItems = computed(() => {
  const items = compareResult.value?.items || []
  return items.filter((one: EvalCompareItem) => one.change === compareFilter.value)
})

void loadSuites()
void ensureAgents()
void loadSuiteOptions()
</script>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.eval-tabs :deep(.el-tabs__header) {
  margin-bottom: 12px;
}
.filter-bar {
  background: var(--ah-surface);
  border-radius: 8px;
  padding: 12px 16px;
  margin-bottom: 12px;
  box-shadow: var(--ah-shadow);
}
.filter-form :deep(.el-form-item) {
  margin-bottom: 0;
  margin-right: 12px;
}
.filter-input,
.filter-select {
  width: 200px;
}
.filter-select-wide {
  width: 280px;
}
.btn-icon {
  margin-right: 4px;
}
.panel {
  background: var(--ah-surface);
  border-radius: 8px;
  padding: 12px 16px 8px;
  box-shadow: var(--ah-shadow);
}
.eval-table :deep(.el-table__header th) {
  text-align: center;
}
/* 套件/Agent：名称与版本/ID 同一行，不换行 */
.eval-table :deep(.el-tooltip__trigger) {
  display: inline-flex !important;
  max-width: 100%;
  vertical-align: middle;
}
.cell-inline {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  max-width: 100%;
  white-space: nowrap;
  vertical-align: middle;
}
.cell-main {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
}
.cell-tag {
  flex: none;
}
/* 状态开关：开关与文案同一行，避免表格行高被撑开 */
.switch-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.switch-text {
  font-size: 12px;
  color: var(--ah-text-secondary);
}
.judge-off {
  color: var(--ah-text-faint);
}
.gate-ok {
  color: var(--ah-success);
}
.gate-fail {
  color: var(--ah-danger);
}
.hint {
  margin-top: 12px;
  color: var(--ah-text-secondary);
  font-size: 12px;
}
.field-tip {
  margin: 6px 0 0;
  color: var(--ah-text-secondary);
  font-size: 12px;
  line-height: 1.45;
}
.field-tip code {
  padding: 0 4px;
  background: var(--ah-neutral-tint);
  border-radius: 4px;
  font-size: 12px;
}
.tag {
  margin-right: 4px;
}
.detail-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 12px 16px;
  align-items: center;
  margin-bottom: 12px;
  font-size: 13px;
  color: var(--ah-text-secondary);
}
.meta-muted {
  color: var(--ah-text-faint);
}
.report-box {
  margin-top: 16px;
}
.report-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 8px;
}
.report-box h3 {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
}
.report-pre {
  max-height: 320px;
  overflow: auto;
  background: var(--ah-surface-muted);
  border-radius: 8px;
  padding: 12px;
  /* 顶部留出图标位置，长行不会被按钮压住 */
  padding-right: 44px;
  font-size: 12px;
  line-height: 1.45;
}
/* JSON 框：作为复制图标的定位容器；图标压在框内右上角 */
.report-frame {
  position: relative;
}
.report-copy {
  position: absolute;
  top: 8px;
  right: 8px;
  z-index: 1;
  width: 26px;
  height: 26px;
  padding: 0;
  color: var(--ah-text-secondary);
}
.report-copy:hover {
  color: var(--ah-primary, #635bff);
}
.full {
  width: 100%;
}
.import-body {
  min-height: 120px;
}
.import-toolbar {
  display: flex;
  justify-content: flex-end;
  margin-bottom: 8px;
}
.compare-block {
  margin-bottom: 12px;
}
.compare-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
}
.compare-delta {
  margin: 0;
  font-size: 14px;
}
.compare-card {
  border: 1px solid var(--ah-border, #ebeef5);
  border-radius: 8px;
  padding: 12px 16px;
  margin-bottom: 12px;
}
.compare-card-head {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  align-items: center;
  margin-bottom: 12px;
}
.compare-card-head .meta-muted {
  margin-left: 8px;
}
.compare-sides {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 16px;
}
.compare-side h4 {
  margin: 0 0 8px;
  font-size: 13px;
}
.compare-side p {
  margin: 0 0 6px;
  font-size: 12px;
  color: var(--ah-text-secondary);
  word-break: break-all;
}
.turn-box {
  padding: 8px 16px 8px 48px;
}
.turn-row {
  display: flex;
  gap: 16px;
  align-items: center;
  padding: 4px 0;
  font-size: 12px;
}
</style>
