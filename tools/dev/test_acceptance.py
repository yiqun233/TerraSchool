"""验收环境保护条件，不访问实际 Docker、账号或数据库。"""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import acceptance as qa


class AcceptanceTests(unittest.TestCase):
    def test_roles_follow_product_templates(self):
        roles = qa.templates()
        self.assertEqual(set(roles), {'START_ORG_ADMIN', 'START_FRONT_DESK', 'START_FINANCE',
                                    'START_MARKETING', 'START_CONSULTANT', 'START_CONSULTANT_LEAD',
                                    'START_LEARNING_ADVISOR', 'START_ACADEMIC', 'START_TEACHER',
                                    'START_HR', 'PRINCIPAL', 'REFUND_EXECUTOR', 'REFUND_CHECKER'})
        self.assertIn('TEACHING_SELF_READ', roles['START_TEACHER'][1])
        self.assertNotIn('TEACHING_READ', roles['START_TEACHER'][1])
        self.assertIn('RECEIPT_REVIEW', roles['START_FINANCE'][1])

    def test_refund_duties_are_separate(self):
        roles = qa.templates()
        for code, expected in [('REFUND_EXECUTOR', {'REFUND_EXECUTE'}),
                               ('REFUND_CHECKER', {'REFUND_PAY', 'REFUND_RECONCILE', 'REFUND_CANCEL'})]:
            actions = set(roles[code][1])
            self.assertEqual({a for a in actions if a.startswith('REFUND_') and a != 'REFUND_READ'}, expected)
            self.assertNotIn('APPROVAL_DECIDE', actions)
            self.assertIn('FUNDS_READ', actions)

    def test_unowned_container_is_rejected(self):
        info = [{'Id': 'abc', 'Config': {'Labels': {'teraschool.acceptance': 'foreign'}}}]
        with patch.object(qa, 'docker', return_value=json.dumps(info)) as docker:
            with self.assertRaisesRegex(RuntimeError, '归属'):
                qa.owned({'id': 'abc', 'tag': 'expected'})
            docker.assert_called_once_with('inspect', 'abc')

    def test_existing_data_is_not_overwritten(self):
        with patch.object(qa, 'sql', side_effect=['f','1']) as sql:
            with self.assertRaisesRegex(RuntimeError, '非空'):
                qa.seed({})
            self.assertEqual(sql.call_count, 2)

    def test_restart_never_resets_passwords(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(qa, 'HOME', Path(tmp)), \
                patch.object(qa, 'sql', return_value='t') as sql:
            with self.assertRaisesRegex(RuntimeError, '账号文件缺失'):
                qa.seed({})
            path = Path(tmp) / 'accounts.txt'
            path.write_text('preserve')
            qa.seed({})
            self.assertEqual(path.read_text(), 'preserve')
            self.assertEqual(sql.call_count, 2)

    def test_only_acceptance_database_via_stdin(self):
        with patch.object(qa, 'docker') as docker:
            qa.sql({'id':'fixture'}, 'select 1')
            self.assertEqual(docker.call_args.args[-1], 'teraschool_acceptance')
            self.assertEqual(docker.call_args.kwargs['data'], 'select 1')
