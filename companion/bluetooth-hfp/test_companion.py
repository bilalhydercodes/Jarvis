"""Unit tests for the BlueZ / PipeWire Bluetooth HFP companion protocol & safety guards."""

import unittest

from hfp_protocol import (
    HfpAtSession,
    is_free_tier_live_model,
    is_quota_error,
    sanitize_caller_text,
    validate_ai_output,
)
from pipewire_audio import resample_pcm16


class CompanionTests(unittest.TestCase):
    def test_ring_caller_id_and_codec_negotiation(self) -> None:
        session = HfpAtSession()
        self.assertEqual(session.feed_line('RING'), ['EVENT:RING'])
        self.assertEqual(session.feed_line('+CLIP: "+919876543210",145'), ['EVENT:CALLER:+919876543210'])
        self.assertEqual(session.state.caller_number, '+919876543210')

        events = session.feed_line('+BCS: 2')
        self.assertIn('SEND:AT+BCS=2', events)
        self.assertEqual(session.state.codec, 'mSBC')

        self.assertEqual(session.feed_line('+CIEV: 2,1'), ['EVENT:CALL_ACTIVE'])
        self.assertTrue(session.state.active_call)
        self.assertEqual(session.feed_line('+CIEV: 2,0'), ['EVENT:CALL_ENDED'])
        self.assertFalse(session.state.active_call)

    def test_free_tier_model_allowlist(self) -> None:
        self.assertTrue(is_free_tier_live_model('gemini-3.1-flash-live-preview'))
        self.assertTrue(is_free_tier_live_model('gemini-live-2.5-flash'))
        self.assertTrue(is_free_tier_live_model('gemini-4-live'))
        self.assertFalse(is_free_tier_live_model('gemini-4-pro'))
        self.assertFalse(is_free_tier_live_model('gemini-4-argon'))
        self.assertFalse(is_free_tier_live_model('gemini-3.8-live-extended-thinking'))
        self.assertTrue(is_quota_error('HTTP 429 RESOURCE_EXHAUSTED'))

    def test_safety_redaction_and_resample(self) -> None:
        self.assertEqual(sanitize_caller_text('My OTP is 482910\nplease check'), 'My [redacted code] please check')
        self.assertIn('cannot share', validate_ai_output('Your OTP is 482910'))
        pcm24 = b'\x00\x01' * 240
        pcm16 = resample_pcm16(pcm24, 24000, 16000)
        self.assertEqual(len(pcm16), 160 * 2)


if __name__ == '__main__':
    unittest.main()
