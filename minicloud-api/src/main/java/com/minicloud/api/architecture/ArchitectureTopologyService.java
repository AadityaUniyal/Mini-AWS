package com.minicloud.api.architecture;

import com.minicloud.api.domain.*;
import com.minicloud.api.messaging.SnsTopic;
import com.minicloud.api.messaging.SqsQueue;
import com.minicloud.api.messaging.SnsService;
import com.minicloud.api.messaging.SqsService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class ArchitectureTopologyService {

    private final VpcRepository vpcRepository;
    private final SubnetRepository subnetRepository;
    private final InstanceRepository instanceRepository;
    private final BucketRepository bucketRepository;
    private final FunctionRepository functionRepository;
    private final SqsService sqsService;
    private final SnsService snsService;

    /** The resources of one account; nothing of other accounts appears. */
    public Map<String, Object> getTopologyGraph(String accountId) {
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();

        // 1. VPCs
        for (Vpc vpc : vpcRepository.findByAccountId(accountId)) {
            nodes.add(Map.of("id", "vpc-" + vpc.getId(), "name", vpc.getName() != null ? vpc.getName() : "VPC", "type", "VPC", "cidr", vpc.getCidrBlock()));
        }

        // 2. Subnets
        for (Subnet sub : subnetRepository.findByAccountId(accountId)) {
            String subId = "sub-" + sub.getId();
            nodes.add(Map.of("id", subId, "name", sub.getName() != null ? sub.getName() : "Subnet", "type", "SUBNET", "cidr", sub.getCidrBlock()));
            if (sub.getVpcId() != null) {
                edges.add(Map.of("source", "vpc-" + sub.getVpcId(), "target", subId, "relation", "contains"));
            }
        }

        // 3. Compute Instances
        for (Instance inst : instanceRepository.findByAccountId(accountId)) {
            String instId = "inst-" + inst.getId();
            nodes.add(Map.of("id", instId, "name", inst.getName() != null ? inst.getName() : "EC2", "type", "EC2", "state", inst.getState().name()));
            if (inst.getSubnetId() != null) {
                edges.add(Map.of("source", "sub-" + inst.getSubnetId(), "target", instId, "relation", "hosted_in"));
            }
        }

        // 4. S3 Buckets
        for (Bucket b : bucketRepository.findByAccountId(accountId)) {
            String bId = "s3-" + b.getName();
            nodes.add(Map.of("id", bId, "name", b.getName(), "type", "S3", "objects", b.getObjectCount()));
        }

        // 5. Lambda Functions
        for (Function f : functionRepository.findByAccountId(accountId)) {
            String fId = "lambda-" + f.getName();
            nodes.add(Map.of("id", fId, "name", f.getName(), "type", "LAMBDA", "runtime", f.getRuntime()));
        }

        // 6. Messaging
        for (SqsQueue q : sqsService.listQueues(accountId)) {
            String qId = "sqs-" + q.getName();
            nodes.add(Map.of("id", qId, "name", q.getName(), "type", "SQS", "fifo", q.isFifo()));
        }
        for (SnsTopic t : snsService.listTopics(accountId)) {
            String tId = "sns-" + t.getName();
            nodes.add(Map.of("id", tId, "name", t.getName(), "type", "SNS"));
            for (var sub : t.getSubscriptions()) {
                if ("sqs".equals(sub.getProtocol())) {
                    edges.add(Map.of("source", tId, "target", "sqs-" + sub.getEndpoint(), "relation", "publishes_to"));
                } else if ("lambda".equals(sub.getProtocol())) {
                    edges.add(Map.of("source", tId, "target", "lambda-" + sub.getEndpoint(), "relation", "invokes"));
                }
            }
        }

        return Map.of("nodes", nodes, "edges", edges, "totalResources", nodes.size());
    }

    public String generateMermaidDiagram(String accountId) {
        List<Subnet> subnets = subnetRepository.findByAccountId(accountId);
        List<Instance> instances = instanceRepository.findByAccountId(accountId);
        StringBuilder sb = new StringBuilder();
        sb.append("flowchart TD\n");
        sb.append("  subgraph Cloud[\"☁️ MiniCloud Virtual Private Cloud\"]\n");

        for (Vpc vpc : vpcRepository.findByAccountId(accountId)) {
            sb.append("    subgraph VPC_").append(sanitize(vpc.getId())).append("[\"🌐 ").append(escape(vpc.getName())).append(" (").append(vpc.getCidrBlock()).append(")\"]\n");
            for (Subnet sub : subnets) {
                if (sub.getVpcId() != null && sub.getVpcId().equals(vpc.getId())) {
                    sb.append("      subgraph SUB_").append(sanitize(sub.getId())).append("[\"🔒 Subnet ").append(escape(sub.getName())).append(" (").append(sub.getCidrBlock()).append(")\"]\n");
                    for (Instance inst : instances) {
                        if (inst.getSubnetId() != null && inst.getSubnetId().equals(sub.getId())) {
                            sb.append("        INST_").append(sanitize(inst.getId())).append("[\"🖥️ ").append(escape(inst.getName())).append(" (").append(inst.getState()).append(")\"]\n");
                        }
                    }
                    sb.append("      end\n");
                }
            }
            sb.append("    end\n");
        }
        sb.append("  end\n\n");

        sb.append("  subgraph ServerlessAndStorage[\"⚡ Serverless & Storage Mesh\"]\n");
        for (Bucket b : bucketRepository.findByAccountId(accountId)) {
            sb.append("    S3_").append(sanitize(b.getName())).append("[\"🪣 S3: ").append(escape(b.getName())).append("\"]\n");
        }
        for (Function f : functionRepository.findByAccountId(accountId)) {
            sb.append("    FN_").append(sanitize(f.getName())).append("[\"λ Lambda: ").append(escape(f.getName())).append(" (").append(f.getRuntime()).append(")\"]\n");
        }
        for (SqsQueue q : sqsService.listQueues(accountId)) {
            sb.append("    SQS_").append(sanitize(q.getName())).append("[\"📬 SQS: ").append(escape(q.getName())).append("\"]\n");
        }
        for (SnsTopic t : snsService.listTopics(accountId)) {
            sb.append("    SNS_").append(sanitize(t.getName())).append("[\"📢 SNS: ").append(escape(t.getName())).append("\"]\n");
            for (var sub : t.getSubscriptions()) {
                if ("sqs".equals(sub.getProtocol())) {
                    sb.append("    SNS_").append(sanitize(t.getName())).append(" -->|\"Fan-out\"| SQS_").append(sanitize(sub.getEndpoint())).append("\n");
                } else if ("lambda".equals(sub.getProtocol())) {
                    sb.append("    SNS_").append(sanitize(t.getName())).append(" -->|\"Invoke\"| FN_").append(sanitize(sub.getEndpoint())).append("\n");
                }
            }
        }
        sb.append("  end\n");

        return sb.toString();
    }

    private String sanitize(Object id) {
        if (id == null) return "unknown";
        return id.toString().replaceAll("[^a-zA-Z0-9_]", "_");
    }

    private String escape(String text) {
        if (text == null) return "";
        // Mermaid has no backslash escapes inside labels; it uses entity codes.
        return text.replace("\"", "#quot;");
    }
}
