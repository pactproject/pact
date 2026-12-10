"""Check the optional DataAccess alert and its kube-state-metrics source."""
from pathlib import Path
import sys
import yaml

docs = [d for d in yaml.safe_load_all(Path(sys.argv[1]).read_text(encoding="utf-8")) if d]
config = next(d for d in docs if d.get("kind") == "ConfigMap" and "custom-resource-state.yaml" in d.get("data", {}))
ksm = yaml.safe_load(config["data"]["custom-resource-state.yaml"])
resource = ksm["spec"]["resources"][0]
assert resource["groupVersionKind"] == {"group": "example.test.io", "version": "v1", "kind": "DataAccess"}
assert resource["labelsFromPath"] == {"name": ["metadata", "name"], "namespace": ["metadata", "namespace"]}
stateset = resource["metrics"][0]["each"]["stateSet"]
assert stateset == {"labelName": "phase", "path": ["status", "phase"], "list": ["Error", "Ready", "Pending"]}
rule = next(d for d in docs if d.get("kind") == "PrometheusRule")
alert = rule["spec"]["groups"][0]["rules"][0]
assert alert["alert"] == "PactDataAccessError"
assert 'customresource_group="example.test.io"' in alert["expr"]
assert 'customresource_version="v1"' in alert["expr"]
assert 'customresource_kind="DataAccess"' in alert["expr"]
assert 'phase="Error"' in alert["expr"] and "== 1" in alert["expr"]
assert alert["for"] == "2m"
assert alert["labels"]["severity"] == "critical"
assert rule["metadata"]["labels"]["release"] == "monitoring-stack"
print("DataAccess alert source, group/version labels and clearing semantics: passed")
