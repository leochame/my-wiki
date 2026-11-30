#!/usr/bin/env python3
"""Generate an unsigned iOS/macOS Apple Health sync shortcut (.shortcut binary plist)."""

from __future__ import annotations

import argparse
import os
import plistlib
import uuid
from pathlib import Path
from typing import Any


def make_text_token(text: str) -> dict[str, Any]:
    return {
        "Value": {"string": text},
        "WFSerializationType": "WFTextTokenString",
    }


def make_value_var_token(output_uuid: str, output_name: str) -> dict[str, Any]:
    return {
        "Value": {
            "string": "\ufffc",
            "attachmentsByRange": {
                "{0, 1}": {
                    "Type": "ActionOutput",
                    "OutputName": output_name,
                    "OutputUUID": output_uuid,
                    "Aggrandizements": [
                        {
                            "Type": "WFPropertyVariableAggrandizement",
                            "PropertyName": "Value",
                        }
                    ],
                }
            },
        },
        "WFSerializationType": "WFTextTokenString",
    }


def make_dict_item(key: str, value_token: dict[str, Any]) -> dict[str, Any]:
    return {
        "WFItemType": 0,  # 0 = Text
        "WFKey": make_text_token(key),
        "WFValue": value_token,
    }


def make_health_filter_action(
    *,
    action_uuid: str,
    output_name: str,
    sample_type: str,
    date_mode: str | None = None,
    group_by: str | None = None,
    unit: str | None = None,
    sort_latest: bool = False,
    limit: int | None = None,
) -> dict[str, Any]:
    templates: list[dict[str, Any]] = [
        {
            "Operator": 4,  # is
            "Property": "Type",
            "Removable": False,
            "Values": {
                "Enumeration": {
                    "Value": sample_type,
                    "WFSerializationType": "WFStringSubstitutableState",
                }
            },
        }
    ]

    if date_mode == "today":
        templates.append(
            {
                "Operator": 1002,  # is today
                "Property": "Start Date",
                "Removable": True,
                "Values": {"Unit": 4},
            }
        )
    elif date_mode == "last_1_day":
        templates.append(
            {
                "Operator": 1001,  # is in the last
                "Property": "Start Date",
                "Removable": True,
                "Values": {
                    "Number": 1,
                    "Unit": 16,  # NSCalendarUnitDay
                },
            }
        )

    params: dict[str, Any] = {
        "UUID": action_uuid,
        "CustomOutputName": output_name,
        "WFContentItemFilter": {
            "Value": {
                "WFActionParameterFilterPrefix": 1,  # All conditions (AND)
                "WFContentPredicateBoundedDate": False,
                "WFActionParameterFilterTemplates": templates,
            },
            "WFSerializationType": "WFContentPredicateTableTemplate",
        },
    }

    if group_by is not None:
        params["WFHKSampleFilteringGroupBy"] = group_by
    if unit is not None:
        params["WFHKSampleFilteringUnit"] = unit
    if sort_latest:
        params["WFContentItemSortProperty"] = "Start Date"
        params["WFContentItemSortOrder"] = "Latest First"
    if limit is not None:
        params["WFContentItemLimitEnabled"] = True
        params["WFContentItemLimitNumber"] = limit

    return {
        "WFWorkflowActionIdentifier": "is.workflow.actions.filter.health.quantity",
        "WFWorkflowActionParameters": params,
    }


def build_shortcut(endpoint_url: str, token: str) -> dict[str, Any]:
    u_steps = str(uuid.uuid4()).upper()
    u_active_kcal = str(uuid.uuid4()).upper()
    u_exercise_min = str(uuid.uuid4()).upper()
    u_resting_hr = str(uuid.uuid4()).upper()
    u_hrv_ms = str(uuid.uuid4()).upper()
    u_weight_kg = str(uuid.uuid4()).upper()
    u_download = str(uuid.uuid4()).upper()

    actions = [
        # 1. Steps (today, Group by Day, unit: count)
        make_health_filter_action(
            action_uuid=u_steps,
            output_name="Steps",
            sample_type="Steps",
            date_mode="today",
            group_by="Day",
            unit="count",
        ),
        # 2. Active Energy (today, Group by Day, unit: kcal)
        make_health_filter_action(
            action_uuid=u_active_kcal,
            output_name="Active Energy",
            sample_type="Active Energy",
            date_mode="today",
            group_by="Day",
            unit="kcal",
        ),
        # 3. Apple Exercise Time (today, Group by Day, unit: min)
        make_health_filter_action(
            action_uuid=u_exercise_min,
            output_name="Exercise Minutes",
            sample_type="Apple Exercise Time",
            date_mode="today",
            group_by="Day",
            unit="min",
        ),
        # 4. Resting Heart Rate (last 1 day, Latest First, Limit 1)
        make_health_filter_action(
            action_uuid=u_resting_hr,
            output_name="Resting Heart Rate",
            sample_type="Resting Heart Rate",
            date_mode="last_1_day",
            sort_latest=True,
            limit=1,
        ),
        # 5. Heart Rate Variability (last 1 day, Latest First, Limit 1, unit: ms)
        make_health_filter_action(
            action_uuid=u_hrv_ms,
            output_name="Heart Rate Variability",
            sample_type="Heart Rate Variability",
            date_mode="last_1_day",
            unit="ms",
            sort_latest=True,
            limit=1,
        ),
        # 6. Weight (Latest First, Limit 1, unit: kg)
        make_health_filter_action(
            action_uuid=u_weight_kg,
            output_name="Weight",
            sample_type="Weight",
            date_mode=None,
            unit="kg",
            sort_latest=True,
            limit=1,
        ),
        # 7. POST JSON to Xiaomi 14 receiver
        {
            "WFWorkflowActionIdentifier": "is.workflow.actions.downloadurl",
            "WFWorkflowActionParameters": {
                "UUID": u_download,
                "WFURL": endpoint_url,
                "WFHTTPMethod": "POST",
                "ShowHeaders": True,
                "WFHTTPHeaders": {
                    "Value": {
                        "WFDictionaryFieldValueItems": [
                            make_dict_item("X-Houji-Token", make_text_token(token)),
                        ]
                    },
                    "WFSerializationType": "WFDictionaryFieldValue",
                },
                "WFHTTPBodyType": "JSON",
                "WFJSONValues": {
                    "Value": {
                        "WFDictionaryFieldValueItems": [
                            make_dict_item("source", make_text_token("Apple Watch")),
                            make_dict_item(
                                "steps", make_value_var_token(u_steps, "Steps")
                            ),
                            make_dict_item(
                                "active_kcal",
                                make_value_var_token(u_active_kcal, "Active Energy"),
                            ),
                            make_dict_item(
                                "exercise_min",
                                make_value_var_token(
                                    u_exercise_min, "Exercise Minutes"
                                ),
                            ),
                            make_dict_item(
                                "resting_hr",
                                make_value_var_token(
                                    u_resting_hr, "Resting Heart Rate"
                                ),
                            ),
                            make_dict_item(
                                "hrv_ms",
                                make_value_var_token(
                                    u_hrv_ms, "Heart Rate Variability"
                                ),
                            ),
                            make_dict_item(
                                "weight_kg",
                                make_value_var_token(u_weight_kg, "Weight"),
                            ),
                        ]
                    },
                    "WFSerializationType": "WFDictionaryFieldValue",
                },
            },
        },
    ]

    return {
        "WFWorkflowMinimumClientVersionString": "900",
        "WFWorkflowMinimumClientVersion": 900,
        "WFWorkflowClientVersion": "2605.0.5",
        "WFWorkflowIcon": {
            "WFWorkflowIconStartColor": 4282601983,
            "WFWorkflowIconGlyphNumber": 59771,
        },
        "WFWorkflowImportQuestions": [],
        "WFWorkflowTypes": ["NCWidget", "Watch"],
        "WFWorkflowInputContentItemClasses": [
            "WFAppStoreAppContentItem",
            "WFArticleContentItem",
            "WFContactContentItem",
            "WFDateContentItem",
            "WFEmailAddressContentItem",
            "WFGenericFileContentItem",
            "WFImageContentItem",
            "WFiTunesProductContentItem",
            "WFLocationContentItem",
            "WFDCMapsLinkContentItem",
            "WFAVAssetContentItem",
            "WFPDFContentItem",
            "WFPhoneNumberContentItem",
            "WFRichTextContentItem",
            "WFSafariWebPageContentItem",
            "WFStringContentItem",
            "WFURLContentItem",
        ],
        "WFWorkflowActions": actions,
        "WFWorkflowHasShortcutInputVariables": False,
    }


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Build SyncMyWikiHealth.unsigned.shortcut (Apple binary plist)."
    )
    parser.add_argument(
        "--url",
        default="http://192.168.1.45:8765/api/apple-health/ingest",
        help="Xiaomi 14 Apple Health ingest URL",
    )
    parser.add_argument(
        "--token",
        default=os.environ.get("HOUJI_BRIDGE_TOKEN", ""),
        help="X-Houji-Token header value (or set HOUJI_BRIDGE_TOKEN)",
    )
    parser.add_argument(
        "--output",
        default="mobile/shortcuts/SyncMyWikiHealth.unsigned.shortcut",
        help="Output path for unsigned .shortcut file",
    )
    args = parser.parse_args()
    if not args.token:
        raise SystemExit("Error: --token or HOUJI_BRIDGE_TOKEN is required.")

    out_path = Path(args.output)
    out_path.parent.mkdir(parents=True, exist_ok=True)

    shortcut = build_shortcut(args.url, args.token)
    with out_path.open("wb") as f:
        plistlib.dump(shortcut, f, fmt=plistlib.FMT_BINARY)

    print(f"Wrote {out_path} ({out_path.stat().st_size} bytes, {len(shortcut['WFWorkflowActions'])} actions)")


if __name__ == "__main__":
    main()
