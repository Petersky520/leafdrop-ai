from pathlib import Path

import pytest
from core.spray import demo
from core.spray_report import describe, inspect_photo, report_html
from agent.models import AgentConfig, AssistantTurn
from agent.orchestrator import AgentOrchestrator, SPRAY_REQUEST
from agent.tools import AgentTools


def test_photo_report_and_local_agent():
    photo, trials = inspect_photo(demo(),26,20)
    assert [t for t,_,_ in trials] == [21,26,31]
    text = describe(photo,trials,demo=True)
    assert '合成示例' in text and '候选 6 处' in text and '未标定' in text
    assert '处/mm²' in describe(photo,trials,scale=2)
    assert 'data:image/png;base64,' in report_html(photo,text)
    class Port:
        def spray_report(self):
            return text
        def snapshot(self):
            raise AssertionError('must not access the unrelated formulation workspace')
    class Model:
        def complete(self, config, system, turns, tools, **opts):
            assert not tools and len(turns)==1 and text in system
            return AssistantTurn('摘要已核对',())
    agent=AgentOrchestrator(Port(),Model())
    agent._history=[dict(role='user',content='private')]
    msg=agent.send_message(AgentConfig(api_key='test-placeholder'),SPRAY_REQUEST).message
    assert msg.content=='摘要已核对' and msg.tool_calls[0].name=='inspect_measurement'


def test_missing_image_is_not_demo():
    with pytest.raises(ValueError, match='打开照片'):
        AgentTools(object()).execute('inspect_measurement',dict(section='spray'),read_only=True)
