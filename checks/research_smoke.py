import unittest
from desktop.research_server import make_payload, unpack


class ResearchSmoke(unittest.TestCase):
    def test_search_is_required_and_storage_is_disabled(self):
        request = make_payload("What is the cutoff?", "Previous web result", "example-model")
        self.assertEqual(request["tools"], [{"type": "web_search"}])
        self.assertEqual(request["tool_choice"], "required")
        self.assertFalse(request["store"])

    def test_source_offsets_and_estimates_are_preserved(self):
        text = "🎯 Registration closes at 6 PM.\nEstimated prep: 90 minutes\nVerified cutoff: 2026-12-04T18:00:00+05:30"
        result = unpack({
            "status": "completed",
            "output": [
                {"type": "web_search_call", "status": "completed"},
                {"type": "message", "content": [
                    {"type": "output_text", "text": text, "annotations": [
                        {"type": "url_citation", "start_index": 2, "end_index": 30, "title": "Organizer", "url": "https://example.org/event"},
                        {"type": "url_citation", "start_index": 2, "end_index": 30, "url": "javascript:alert(1)"},
                    ]}
                ]},
            ],
        })
        self.assertEqual(result["prepMinutes"], 90)
        self.assertEqual(result["cutoff"], "2026-12-04T18:00:00+05:30")
        self.assertEqual(len(result["sections"][0]["citations"]), 1)
        self.assertEqual(result["sections"][0]["citations"][0]["start"], 2)

    def test_does_not_claim_unsourced_output_as_research(self):
        with self.assertRaises(ValueError):
            unpack({"status": "completed", "output": [
                {"type": "message", "content": [{"type": "output_text", "text": "Unverified."}]},
            ]})


if __name__ == "__main__":
    unittest.main()
