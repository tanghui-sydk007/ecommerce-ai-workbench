"""#14 可选的本机读取负载。仅在新建临时数据库内批量铺设合成记录。"""

from time import perf_counter
from uuid import UUID, uuid4

from collaboration import button, demo, expect, login, ready

PATH = "tasks/US-203/display"


def seed(project, port, token, tenant):
    assert project.temporary
    location = dict(kind="FIELD", slot="field-1")
    target = dict(location=location, locale="ja-JP", revision="v1", expected="35 mm", basis="guide#2", goal="CURRENT")
    evidence = dict(kind="OBSERVATION", method="MANUAL", source="load", event="1", sourceRevision="1",
                    reference="fixture", mapping="L-JP", market="JP", locale="ja-JP", sku="CABLE-01", variant="B",
                    location=location, observedAt="2026-12-12T11:00:00+09:00", receivedAt="2026-12-12T11:01:00+09:00",
                    value="35 mm", coverage="CLEAR")
    first = str(uuid4())
    demo.request(port, token, PATH, dict(version=0, mapping="L-JP", action="CREATE", requestId=first, target=target))
    demo.request(port, token, PATH, dict(version=1, mapping="L-JP", action="RECORD", requestId=str(uuid4()),
                                         targetId=first, evidence=evidence))
    # Duplicate only the shape of those two synthetic records. The measured reads use real demo credentials.
    sql = f"""BEGIN;
        SET LOCAL workbench.merchant = '{UUID(tenant)}';
        SET LOCAL workbench.subject = '{UUID(int=1)}';
        WITH examples AS MATERIALIZED (
            SELECT * FROM display_record WHERE merchant_id = '{UUID(tenant)}' AND mapping='L-JP'
        ), slots AS MATERIALIZED (
            SELECT n,gen_random_uuid() goal_id,gen_random_uuid() proof_id FROM generate_series(2,1000) n
        ), entries AS (
            SELECT e.*, s.n, s.goal_id, CASE WHEN e.command='CREATE' THEN s.goal_id ELSE s.proof_id END id,
                   (s.n-1)*2+e.version AS sequence,
                   CASE WHEN e.command='CREATE' THEN jsonb_set(e.body,'{{target,location,slot}}',to_jsonb('field-'||s.n))
                        ELSE jsonb_set(e.body,'{{evidence,location,slot}}',to_jsonb('field-'||s.n))
                             || jsonb_build_object('targetId',s.goal_id) END AS data
              FROM examples e CROSS JOIN slots s
        ), commands AS (
            SELECT *, (CASE WHEN command='RECORD' THEN jsonb_set(data,'{{evidence,event}}',to_jsonb(n::text))
                           ELSE data END) || jsonb_build_object('version',sequence-1,'requestId',id) AS payload
              FROM entries
        )
        INSERT INTO display_record (merchant_id,store_id,workspace,object_id,mapping,version,request_id,
                                    actor_id,target_id,command,parameter_digest,body)
        SELECT merchant_id,store_id,workspace,object_id,mapping,sequence,id,actor_id,goal_id,command,
               sha256(convert_to(payload::text,'UTF8')),payload FROM commands;
        COMMIT;"""
    result = project.compose("exec", "-T", "postgres", "psql", "-X", "-v", "ON_ERROR_STOP=1",
                             "-U", "workbench_migrator", "-d", "workbench", "-c", sql, capture=True)
    assert "INSERT 0 1998" in result.stdout


def measure(browser, port, project, users, tenant):
    seed(project, port, users["WESTOP"], tenant)
    page = login(browser, port, users["WESTCS"], "goods/US-203?panel=content")
    page.get_by_label("文案店铺").select_option("L-JP")
    expect(page.get_by_label("文案店铺")).to_have_value("L-JP")
    button(page, "页面与素材核验").click()
    picker = page.get_by_label("核验位置", exact=True)
    expect(picker.locator("option")).to_have_count(1000)
    lookup, reads = [], []
    for index in range(33):
        position = (index * 137) % 1000
        start = perf_counter()
        picker.select_option(index=position)
        expect(page.locator(".reading h2")).to_have_text(f"field-{position + 1} · v1")
        expect(page.get_by_test_id("display")).to_have_text("相符")
        locate = perf_counter() - start
        start = perf_counter()
        with page.expect_response("**/api/demo/" + PATH + "?mapping=L-JP") as response:
            button(page, "重新读取").click()
        assert response.value.ok
        ready(page)
        expect(page.locator(".reading h2")).to_have_text(f"field-{position + 1} · v1")
        expect(page.get_by_test_id("display")).to_have_text("相符")
        read = perf_counter() - start
        if index >= 3:
            lookup.append(round(locate * 1000))
            reads.append(round(read * 1000))
    page.close()
    print("日店 1,000 个位置和 1,000 份观察。Chromium 预热 3 轮后连续 30 轮，P95 取第 29 项。", flush=True)
    for name, times in (("定位", lookup), ("整页回读", reads)):
        print(name, "P95", sorted(times)[28], "ms，超过 2 秒", sum(t > 2000 for t in times),
              "次，样本（ms）", times, flush=True)
