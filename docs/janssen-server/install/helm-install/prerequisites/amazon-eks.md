---
tags:
  - administration
  - installation
  - helm
  - EKS
  - Amazon Web Services
  - AWS
---

# Amazon EKS Cluster Setup

This guide covers the prerequisites and cluster creation specific to Amazon Elastic Kubernetes Service (EKS).

## Prerequisites

1. Install [AWS CLI](https://docs.aws.amazon.com/cli/latest/userguide/getting-started-install.html)

2. Configure your AWS user account using the [aws configure](https://docs.aws.amazon.com/cli/latest/userguide/cli-configure-files.html) command. This user account must have permissions to work with Amazon EKS IAM roles, service-linked roles, AWS CloudFormation, and VPC resources.

3. Install [kubectl](https://docs.aws.amazon.com/eks/latest/userguide/install-kubectl.html)

4. Install [eksctl](https://docs.aws.amazon.com/eks/latest/userguide/getting-started-eksctl.html)

5. Install [Helm](https://helm.sh/docs/intro/install/)

## Create the EKS Cluster

```bash
eksctl create cluster --name janssen-cluster --nodegroup-name jans-nodes --node-type NODE_TYPE --nodes 2 --managed --region REGION_CODE
```

Replace `NODE_TYPE` with an instance type (for example: `t3.xlarge`, `m5.large`) and `REGION_CODE` with your AWS region (for example: `us-east-1`, `eu-west-1`). Adjust `nodes` as per your desired cluster size.

## Install the EBS CSI Driver

The EBS CSI driver requires an IAM role or ServiceAccount with appropriate permissions for EBS CSI operations. See the [EBS CSI IAM role guide](https://docs.aws.amazon.com/eks/latest/userguide/csi-iam-role.html) for setup instructions.

To attach volumes to your pods, install the Amazon [EBS CSI driver](https://docs.aws.amazon.com/eks/latest/userguide/ebs-csi.html).

## Create the Janssen Namespace

```bash
kubectl create namespace jans
```

## Next Steps

Proceed to [External Access](../external-access.md) to configure traffic routing.
