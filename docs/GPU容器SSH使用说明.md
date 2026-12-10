# 学校 GPU 容器 SSH 使用说明

> 给要在学校 GPU 上做模型微调的同学。推理接口的用法见 [SFT 接口说明](SFT接口说明.md)。
> 配置日期：2026-11-18。**2026-12-10 更新**：node-10 重启后旧容器（43998/44855）已失效，换成新容器，端口见下表；开容器的方法见第五节。

## 一、容器信息

| 项 | 值 |
|---|---|
| SSH 地址 | `10.8.110.32`，端口 **`32666`**（对应容器内的 2222） |
| 用户名 | `zkpk`（大家共用） |
| 登录方式 | **只能用 SSH 密钥**，密码登录已关闭 |
| 推理接口 | 容器内 `127.0.0.1:8000`，**只在容器本机监听**。平台虽然把 8000 映射到了 `10.8.110.32:40101`，但从外面访问不到；自己电脑上测试用 SSH 端口转发（见第二节） |
| 可访问范围 | 仅校园网 |
| 平台位置 | 节点 node-10，实例 `chapter-zxq-1-1796884547121`，属于老师账号下的课程「银盾反诈模型推理」 |
| 硬件 | NVIDIA L40 46 GB × 1；平台按 16 核 / 64 GB 内存申请（实际没做硬限制，但请别超用，整台机器是共享的）；磁盘约 8 TB |
| 软件 | Ubuntu、Python 3.10、torch 2.3.1+cu121、transformers 4.4x；**没有 sudo**，pip 包装在用户目录（`pip install` 即可） |
| 外网 | 能访问 GitHub、清华 pip 镜像、ModelScope、hf-mirror.com |

⚠️ 这两个端口号是平台分配的，**容器重建后会变**，以群里最新通知为准。

## 二、第一次登录

**1. 生成自己的密钥**（已经有的跳过）

```bash
ssh-keygen -t ed25519        # 一路回车即可
```

**2. 把公钥发给管理员**

```bash
cat ~/.ssh/id_ed25519.pub
```

把输出的那**一行**发过去（以 `ssh-ed25519` 开头），末尾最好改成自己的名字，方便管理。
**只发 `.pub` 公钥。没有 `.pub` 的那个是私钥，绝对不要发给任何人。**

**3. 登录**

管理员加好之后：

```bash
ssh -p 32666 zkpk@10.8.110.32
```

建议写进 `~/.ssh/config`，以后直接 `ssh yindun-gpu`：

```
Host yindun-gpu
    HostName 10.8.110.32
    Port 32666
    User zkpk
```

VS Code 装上 Remote-SSH 插件后，选 `yindun-gpu` 就能直接在容器里写代码。
传文件用 `scp -P 32666 本地文件 zkpk@10.8.110.32:~/work/你的名字/`（注意 scp 的端口参数是大写 `-P`）。

想在自己电脑上直接调推理接口，开一个端口转发，然后访问本机 `http://127.0.0.1:8000`：

```bash
ssh -p 32666 -N -L 8000:127.0.0.1:8000 zkpk@10.8.110.32
```

## 三、使用规则（大家共用一张卡，请务必遵守）

1. **各自在自己的目录工作**：`~/work/<名字>/`。不要改动别人的目录，也不要改 `~/yindun`、`~/models`、`~/sshd`
2. **训练前先停推理服务，训练完再开**。推理服务常驻约 18 GB 显存，7B 模型 LoRA 微调还要 25~40 GB，
   两者加起来超过 46 GB，同时跑会爆显存：
   ```bash
   kill $(pgrep -f 'tools/sft_server.py.*--port 8000')   # 停推理服务（在容器里执行）
   # ……训练……
   SFT_MAX_NEW=768 bash ~/yindun/tools/school_gpu_bringup.sh   # 恢复推理服务和隧道
   ```
   ⚠️ 推理服务是线上第三票（华为云通过反向隧道调用它），**停了第三票就降级**。
   停服务前在群里说一声，演示期间不要停。不要通过 SSH 远程执行 `pkill -f sft_server.py`，会连自己的 SSH 会话一起杀掉
3. **同一时间只跑一个训练任务**。开训前用 `nvidia-smi` 看一眼显存有没有被占用
4. **长任务一定要用 `nohup` 放到后台**，否则 SSH 一断训练就停了（容器里没有 tmux，也没有 sudo 权限装）：
   ```bash
   cd ~/work/名字
   nohup python3 train.py > train.log 2>&1 &
   tail -f train.log          # 看进度，Ctrl+C 只是退出查看，不会停训练
   ```
5. **只能做 LoRA / QLoRA**。7B 模型全参数微调这张卡装不下
6. 原始权重在 `~/models/JimmyMa99/AntiFraud-SFT`，大家共用，**只读**。
   训练输出放进自己的目录，不要覆盖原始权重

## 四、数据会丢，记得备份

**已实测：在平台上「删除实验」之后，容器磁盘会被整个清空。** 代码、权重、训练结果都没了。

- 训练出的 LoRA 权重和日志要及时拷回本地，或者推到 GitHub / ModelScope：
  ```bash
  scp -P 32666 -r zkpk@10.8.110.32:~/work/你的名字/output ./
  ```
- 容器重建后，SSH 服务和公钥也要重新配（见第五节），之前登记的公钥需要重新加
- 2026-12-10 换容器时，旧容器里的 LoRA v2、v3 已经随磁盘一起丢失，只剩本地备份的 v1

## 五、管理员操作

**添加学生公钥**（在容器里执行）：

```bash
echo 'ssh-ed25519 AAAA...学生公钥... 张三' >> ~/.ssh/authorized_keys
```

**移除某个人**：编辑 `~/.ssh/authorized_keys`，删掉对应那一行。

### 开容器（平台网页）

平台地址 `http://10.8.110.3`（校园网直连），用老师的工号登录。
**不要用「实训中心」**（跳转到 ai.ileapcloud.com，打不开，管理员也说别用），按教师课程的方式开：

1. 教学中心 → 课程管理 → 课程「银盾反诈模型推理」→ 课程目录 →「SFT推理服务」→「SFT推理服务第1节」
2. 这一节已经配好实验：镜像 `cuda-cudnn全装好`，16 核 / 64 GB / 1 GPU，端口 **8000 和 2222**，
   「实验结束后自动删除运行系统」已关闭，实验时长 99999 分钟
3. 点「开始实验」。每个老师同一时间只能开一个实验
4. 外放端口在实验页右侧「外放端口：port-2222:xxxxx, port-8000:xxxxx」

如果要新建一节：实验里**必须挂一份实验手册**，否则这一节显示「无实验」，没有「开始实验」按钮。

⚠️ 「关闭/删除实验」会清空容器磁盘（权重、代码、训练结果、隧道私钥全没）。没有必要不要关。

**容器重建后恢复 SSH**：平台自带的 22 端口转发不通，所以 SSH 用普通用户身份在 2222 端口另起一个。
平台网页里的终端（noVNC）可能打不开，可以用 VNC 客户端直连容器的图形桌面打开终端（地址在实验详情里，2026-12-10 这台是 `10.8.110.32:35577`，仅校园网），然后执行：

```bash
mkdir -p ~/.ssh ~/sshd && chmod 700 ~/.ssh
echo '管理员公钥' >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys
ssh-keygen -q -t ed25519 -N '' -f ~/sshd/hostkey
cat > ~/sshd/config <<'EOF'
Port 2222
HostKey /home/zkpk/sshd/hostkey
PidFile /home/zkpk/sshd/sshd.pid
PasswordAuthentication no
KbdInteractiveAuthentication no
ChallengeResponseAuthentication no
PubkeyAuthentication yes
AuthorizedKeysFile .ssh/authorized_keys
UsePAM no
X11Forwarding no
Subsystem sftp /usr/lib/openssh/sftp-server
EOF
/usr/sbin/sshd -f ~/sshd/config -E ~/sshd/log
```

新的外放端口在平台容器页右侧「外放端口：port-2222:xxxxx」。

### 恢复推理服务和反向隧道（第三票）

磁盘被清空后（新容器），在自己电脑的仓库目录里把代码传上去，再在容器里装依赖、下权重（约 16 GB，实测 4 分钟）：

```bash
# 自己电脑上：容器里没有 rsync 和 git 仓库，直接打包传 tools/
tar czf - tools | ssh -p 32666 zkpk@10.8.110.32 'mkdir -p ~/yindun && tar xzf - -C ~/yindun'
```

```bash
# 容器里
pip install -i https://pypi.tuna.tsinghua.edu.cn/simple "transformers>=4.45,<4.50" accelerate soundfile "modelscope<1.30" sentencepiece
python3 -c "from modelscope import snapshot_download as d; d('JimmyMa99/AntiFraud-SFT', cache_dir='/home/zkpk/models')"
ssh-keygen -t ed25519 -N '' -f ~/.ssh/tunnel_ed25519 -C school-gpu-tunnel
cat ~/.ssh/tunnel_ed25519.pub
```

把公钥交给有华为云服务器 root 权限的同学，写进 `/home/tunnel/.ssh/authorized_keys`，前面加限制（整行）：

```
restrict,port-forwarding,permitlisten="127.0.0.1:8099" ssh-ed25519 AAAA...（公钥） school-gpu-tunnel
```

然后一条命令拉起推理服务和隧道，并自检：

```bash
SFT_MAX_NEW=768 bash ~/yindun/tools/school_gpu_bringup.sh          # 启动（已在跑的不会重启）
bash ~/yindun/tools/school_gpu_bringup.sh --check                  # 只看状态
SFT_MAX_NEW=768 bash ~/yindun/tools/school_gpu_bringup.sh --restart  # 强制重启服务和隧道
```

验收：`curl -s http://123.249.25.139:8080/api/health` 里 `"sft"` 一项为 `"ok": true`。华为云上的 Node 不用重启。

**容器重启但没有删除时**（比如服务器断电后重新拉起），sshd、推理服务、隧道都不会自己启动：
先在 VNC 终端里执行上面 sshd 那段的最后一行，再 SSH 登录执行 `SFT_MAX_NEW=768 bash ~/yindun/tools/school_gpu_bringup.sh`。
演示前一天跑一次 `--check`。
