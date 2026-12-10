# ZeroTermux Terms of Use and Disclaimer

**Version: 1.0**

**Effective date: 2026-12-10**

**Last updated: 2026-12-10**

**Published by: the ZeroTermux project**

## Before you start

Thank you for using ZeroTermux. Before you start using this software, please note the following:

* Commands, scripts and automated tasks can modify, overwrite or delete data on local and remote systems.
* Each way of running Linux has its own scope of permissions and isolation, and some runtime environments do not provide complete security isolation.
* Grant system permissions with care, and keep passwords, SSH private keys, API keys and other credentials safe.
* Third-party plugins, packages, system images and external services may carry their own security risks and usage restrictions.
* Back up important data regularly. Data sync, environment export and restore do not fully replace independent backups.
* This software is an open-source tool provided as is. Being able to connect to artificial intelligence, external storage or other third-party services does not mean that ZeroTermux provides or operates those services.

The above is a summary of the main risks. The full terms of use and disclaimer follow.

# Chapter 1. General provisions and nature of the project

## Article 1. Nature and scope of the software

ZeroTermux is an open-source Linux environment and session manager for Android. It provides management of local Linux runtime environments, connections to remote hosts, terminal interaction, data management, connections to third-party services and extensibility through plugins.

The software is developed jointly by the project maintainers and community contributors. Some of its features depend on other open-source projects, third-party components, system interfaces and external resources.

This statement applies to the release, test, development and preview versions officially published by the ZeroTermux project, and to the components, features and materials provided with the software.

Use, modification and redistribution of the software and its source code are governed by the open-source licenses that apply to each part.

## Article 2. Independence of the project

ZeroTermux is an independently developed and maintained open-source project. It is not the official Termux application or an official Termux distribution.

References to Termux and its software ecosystem, compatibility support, use of its components and technical integration with it are all based on the corresponding open-source licenses and applicable rules.

Unless the rights holders have expressly stated otherwise, none of the above indicates any affiliation, agency, sponsorship, official approval or endorsement between ZeroTermux and the official Termux project.

References to and integration of other open-source projects, third-party technologies, software components and external services likewise do not in themselves constitute official cooperation with or authorization from the rights holders concerned.

The independence described in this article does not affect the rights that ZeroTermux lawfully holds under the relevant open-source licenses.

# Chapter 2. Lawful use and limits of responsibility

## Article 3. Lawful use and user responsibility

Users shall comply with applicable laws and regulations and bear the responsibility that the law assigns to them for the operations they carry out with this software and for the results of those operations.

Users shall make sure that they have the lawful right to use, or explicit authorization for, the devices, servers, networks, accounts, files and other resources they access, connect to, manage or operate.

Users shall not use this software for activities that violate applicable laws and regulations, infringe the lawful rights of third parties, gain unauthorized access to systems, obtain data illegally, attack networks or are otherwise unlawful.

ZeroTermux provides general-purpose technical capabilities. This does not mean that the project approves, authorizes or guarantees any user's specific purpose, operations or results.

The technical capabilities, configuration options, operating interfaces and documentation provided with this software do not establish that any particular operation is lawful, appropriate or safe.

## Article 4. Limits of responsibility between the software tool and external services

ZeroTermux mainly provides a software tool, runtime environment management, a user interface, protocol support and a framework for connecting to related technologies.

Unless the project states otherwise, ZeroTermux is not the provider or operator of the third-party services, remote servers, software repositories, artificial intelligence models, cloud storage or other external resources that users access, configure, deploy or use through this software.

The ability of this software to connect to, configure, help deploy and manage third-party services does not mean that the project takes on the operation, hosting, maintenance, billing or account management of those services, or guarantees their continued availability.

Each party bears responsibility according to what it actually does, the features or services it provides, applicable law and the relevant agreements.

The descriptions in this statement of third-party services and of the risks of user operations do not release ZeroTermux from the responsibility it bears by law for its own software design, code, distribution, data processing or other conduct.

# Chapter 3. Runtime environments and system security

## Article 5. Runtime methods and compatibility

ZeroTermux supports several ways of running Linux. They may differ in performance, compatibility, system permissions, security isolation, resource access and supported features.

Depending on the device hardware, the Android version, the manufacturer's customizations, system permissions, runtime components and other factors, some features may not work, or may behave differently on different devices.

The project does not guarantee that:

* every device supports every runtime method;
* every Linux distribution and package can be installed and run;
* different runtime environments behave exactly the same;
* compatibility is preserved after system or third-party component updates;
* every runtime method meets particular requirements for performance, security or stability.

Users should choose a runtime method that suits their device and their actual needs.

Support for a particular runtime method does not mean that the project guarantees its underlying implementation, its upstream maintenance or all of its features.

## Article 6. Security isolation and system access

The isolation of the Linux runtime environments managed by ZeroTermux depends on the runtime mechanism used, Android's security policies and the permissions that have been granted.

Some runtime methods mainly provide compatibility with the Linux user space and do not form a complete or independent security boundary.

PRoot, chroot-ng, chroot and other runtime methods each have their own technical characteristics. Being called a Linux environment, a container or something similar does not mean that a runtime provides isolation at the level of a virtual machine or any other form of complete security isolation.

Different runtime environments are not necessarily isolated from one another either.

Programs in a runtime environment may, within the permissions they actually have, access Android application data, shared storage, network resources, device interfaces and other authorized resources, and may affect the host system, other runtime environments or user data.

Users should take appropriate security measures for programs that are of unknown origin, untrusted or potentially destructive.

Unless a runtime method explicitly provides and implements the corresponding security guarantees, it should not be used as a dedicated security sandbox for running malicious programs, untrusted code or other high-risk tasks.

## Article 7. System permissions and superuser permissions

Some features of this software may require Android system permissions, superuser (root) permissions, third-party authorization services or other extended permissions.

Such permissions may give the software and the programs it runs more access to the system than an ordinary Android application has.

The Linux user identity, administrator identity or simulated root identity shown in ZeroTermux is not necessarily the same as the actual permissions on the Android host system. Users should judge the real scope of permissions of an operation from the runtime method they have chosen.

With superuser or other extended permissions, some operations may directly affect the Android system, device settings, file systems, network settings, and the data or operation of other applications.

Improper use of such permissions may lead to:

* damaged system files or settings;
* malfunctioning device features;
* applications or the operating system failing to run normally;
* weakened security protections;
* loss, corruption or disclosure of personal data;
* a device that no longer starts normally.

Users should fully understand the purpose and risks of these permissions and grant and use them with care.

Responsibility for the effects of users obtaining root permissions themselves, unlocking devices, modifying the system, changing security policies or using third-party permission management tools is determined by what was actually done and by applicable law.

## Article 8. Commands, scripts and automated operations

ZeroTermux provides a terminal, command execution, software installation, file management, and the creation, stopping and deletion of environments, along with related management features.

The software and its plugins may also support startup scripts, environment initialization, shortcut commands, batch operations, automated tasks and other configurable execution mechanisms.

Before running a command or script or enabling an automated task, users should understand its content, purpose, conditions of execution, scope of permissions and possible effects.

Some commands and operations cannot be undone, including but not limited to deleting files, overwriting data, changing system settings, changing access permissions, terminating processes and deleting runtime environments.

Automated tasks may run when certain conditions are met, and may keep running or repeat without the user's real-time involvement.

Users should pay particular attention to the scope and potential effects of automated operations that modify files, delete data, change permissions, access the network, connect to remote hosts or incur costs.

The confirmations, risk notices, error handling and other safeguards provided by the software only reduce the risk of mistakes. They cannot guarantee that every mistaken operation or potential damage is prevented.

Commands and scripts obtained from the internet, communities, third-party documentation, artificial intelligence services or other sources should only be run after their content and effects have been confirmed.

Before important operations, users are advised to confirm the target environment, the scope of the operation and that the relevant data is backed up, and to set up suitable monitoring, termination and recovery for automated tasks that run continuously or repeatedly.

## Article 9. File access and shared storage

ZeroTermux and its runtime environments may access files and directories authorized by the user through Android system interfaces, shared storage, the file picker, file providers, storage mounts or other means.

This access is affected by the Android version, permission settings, the file system type, the runtime mechanism and other factors.

Files and directories that the user has authorized may be read, modified, copied or deleted by programs, plugins or automated tasks in a runtime environment, within the permissions those have.

Files exported, shared or handed to other applications through this software may leave the access control that the software originally applied.

Users should pay attention to the content of shared files, who receives them, their access permissions and the protection of sensitive information.

Uninstalling the application, clearing its data, revoking storage permissions or changing file access settings may make environments, settings, files and other data inaccessible or unrecoverable.

## Article 10. Network services and exposed ports

Through the runtime environments managed by ZeroTermux, users can install, configure or start network services and other programs that communicate over the network.

Such programs may listen on network ports, open outgoing connections, accept requests from other devices, or provide access to files and other resources over the network.

How far a service can actually be reached over the network depends on the runtime method, the listening address, the device's network settings, firewalls, permission settings and other factors.

ZeroTermux does not operate the network services that users deploy themselves, and does not guarantee their authentication, security protection or ongoing maintenance.

Users should confirm for themselves how widely such services are exposed, and check their access control, authentication and security settings.

Users should pay particular attention to the risks of unauthorized access, data leaks and other network security problems for services opened to outside networks through port forwarding, proxies, tunnels, shared networks or other means.

## Article 11. Background operation and session lifecycle

Runtime environments, terminal sessions, network connections, service processes and other tasks in ZeroTermux may keep running after the application's interface is closed, the device is locked or the application moves to the background.

Closing a page, leaving the application's interface, disconnecting a terminal or turning off the screen does not necessarily mean that the related runtime environments, programs, services and tasks have stopped.

Users should manage runtime environments and background tasks actively according to their needs.

Background tasks may also be paused, restricted or forcibly terminated because of Android's process management, battery optimization, memory management, manufacturer restrictions and other system behavior.

The project does not guarantee that local runtime environments, background tasks and remote connections keep running in every device state.

For services, computing tasks or important operations that must keep running, users should take suitable measures for status checks, saving data and recovering from failures.

## Article 12. Device resources and effects on hardware

Running Linux environments, compiling software, running computing tasks, downloading files, running background services and using other related features may consume the device's processor, memory, storage space, battery and network resources.

Running for a long time, under high load or with several environments at once may lead to:

* a rise in device temperature;
* fast battery drain;
* lower system performance;
* insufficient storage space;
* background applications being terminated by the system;
* more network traffic;
* other applications or device features being affected.

Users should allocate resources sensibly according to the device's performance, cooling, free storage space and their actual needs.

The resource usage, running status and performance data shown by the software may be affected by system interfaces, the way statistics are collected, permissions and sampling, and may not fully reflect how the device is actually running.

# Chapter 4. Remote connections and credential management

## Article 13. Remote connections and SSH security

ZeroTermux provides remote connections such as SSH, which let users access and manage remote devices and systems they are authorized to use.

In these features ZeroTermux provides client connections, terminal interaction, session management and related settings. This does not make it the provider, owner or operator of the servers, remote devices, networks or business systems that users connect to.

Users should confirm for themselves the identity, address, access permissions and security settings of remote hosts, and keep the related credentials safe.

Remote commands and other operations carried out through this software may directly affect the target server, network services, business systems and the data they hold.

Before working on important systems or production environments, users are advised to confirm the connection target, the host's identity, their permissions and the content of their commands.

Users should treat host authentication failures, changed host keys and other connection security warnings with care, and should not continue connecting before the risk is understood.

Remote devices, network services and their operation are the responsibility of their owners or administrators.

Network interruptions, server faults, system policies and other factors may interrupt remote connections, lose session state or make it impossible to confirm the result of a command in time.

Users should not judge whether a remote task has finished or stopped only from the connection status shown by the client.

## Article 14. Credentials and key security

The software may let users save, import, export or sync account passwords, SSH private keys, API tokens, access keys and other credentials.

Users should manage access to their devices and their credentials properly, and avoid disclosing them to unauthorized people, applications or services.

The security of credentials may be affected by the device's security state, system permissions, third-party plugins, sync services, user actions and other factors.

A stolen device, a compromised system, disclosed credentials or improper authorization may lead to unauthorized access to local and remote resources.

Every mechanism for saving, encrypting or controlling access to credentials has its scope and technical limits, and cannot guarantee that credentials will never leak in every device state and attack scenario.

Users should pay particular attention to where credentials they export, copy, share or upload themselves are stored, who receives them and who can access them.

If credentials may have been disclosed, users are advised to revoke or replace them promptly and check the devices and services affected.

# Chapter 5. Third-party ecosystem and extensions

## Article 15. Third-party packages, images and the software supply chain

ZeroTermux may obtain Linux system images, packages, runtime components and related resources from third-party software repositories, mirror sites, official distribution channels and other external sources.

These resources may be maintained by independent developers, organizations or service providers, and are subject to their own open-source licenses, terms of service and distribution policies.

ZeroTermux provides software source configuration, resource downloads, environment installation and related management. Except for resources that the project itself explicitly maintains and provides, the project is not the operator or maintainer of these third-party repositories, mirror sites, Linux distributions or packages.

The project cannot fully control the content, update frequency, availability, integrity or security of third-party resources.

Third-party resources and their dependencies may contain undiscovered vulnerabilities, malicious code, build errors, compatibility defects or other supply chain risks.

A component coming from a public source project, an official repository or another trusted channel does not mean that it is free of security problems.

Signature verification, integrity checks, source checks and other security mechanisms have technical limits. They cannot prove that software is free of vulnerabilities or malicious behavior.

Third-party resources may change, be interrupted or stop being provided because of changes in maintenance policy, network faults, security problems, license changes or other reasons.

A resource being recommended, preset or offered for download by the software does not mean that the project gives any additional guarantee of its security, stability or continued availability.

The project may change dependency versions, distribution methods or the availability of related features in view of known security problems, the state of upstream maintenance and other reasonable factors.

Users should fully understand the risks of software sources, runtime components and other dependencies that they add, replace or modify themselves, and of turning off signature verification, integrity checks or other security checks.

## Article 16. Plugins and extensions

ZeroTermux supports plugins that extend the application's features, change its behavior, modify its interface and enhance its runtime environments.

Plugins may be provided by the ZeroTermux project, community contributors or other third-party developers.

ZeroTermux provides a plugin framework, plugin management and related distribution channels. The features, internal implementation and maintenance of a third-party plugin, and the external services it depends on, are the responsibility of the plugin's developer.

Different plugins may have different permission requirements, compatibility requirements, scopes of data access and ways of running.

Some plugins may access local files, terminal sessions, runtime environments, network services and other resources, and may change the application's original behavior, interface, workflows or runtime environment settings.

Third-party plugins may include their own update mechanisms, network requests, automated operations, external dependencies and data processing.

What a plugin can actually do and access depends on its implementation, the plugin framework, system permissions and related settings.

Being listed, shown or recommended in the plugin market, an install count, a compatibility label or other information does not constitute an absolute guarantee of a plugin's security, stability, completeness or continued maintenance.

Before installing a plugin, users should learn about its source, developer, features, permissions and potential risks, and should be careful with plugins of unknown origin or that have not been sufficiently verified.

For external services reached through third-party plugins, the service content, usage restrictions, fees, privacy policy and related responsibilities are borne by the corresponding service provider according to law.

Third-party plugin developers bear responsibility according to law for the plugins and related services they provide.

The project may change the listing status or distribution of plugins for reasons of security, compatibility, maintenance status, license requirements or other reasonable grounds.

Such changes do not affect the rights users have already obtained under the applicable open-source licenses, and do not release the project from the responsibility it bears by law.

## Article 17. Artificial intelligence connection framework and external model services

The artificial intelligence features in ZeroTermux are a technical connection framework and interaction tool. They let users configure, connect to and use the artificial intelligence models, API endpoints or compatible services that they choose themselves.

ZeroTermux itself does not provide artificial intelligence models, model inference, artificial intelligence API services, computing resources, model accounts, usage quotas or related commercial services.

The project does not train, operate or maintain the artificial intelligence models and services that users connect to through the software.

The artificial intelligence capabilities users obtain through the software come from external services, local models or other independent model runtimes that users configure themselves.

The availability, model capabilities, output, usage limits, billing, data processing policies and terms of service of artificial intelligence services are determined by the corresponding model developers, service providers or runtime administrators.

Providing a way to connect does not mean that the project approves, recommends, authorizes or guarantees any artificial intelligence model or service.

Content generated by artificial intelligence may be wrong, inaccurate, incomplete, out of date or unsuitable for the current environment, and may include destructive or otherwise risky commands, scripts and settings.

Users should check and verify such content before running or adopting it, and should not treat artificial intelligence output as reliable instructions or professional advice.

If a feature can send terminal content, logs, file contents, conversations or other context to the artificial intelligence service the user has configured, users should understand exactly what is sent and the receiving party's data processing policy.

Users should not submit sensitive information, private keys, passwords, access tokens, personal data, trade secrets or other information unsuitable for disclosure to artificial intelligence services without proper authorization.

Users should make sure that the models, accounts, API keys and service endpoints they use come from lawful sources and are authorized for their use.

Fees, account restrictions, quota consumption, service interruptions and other matters arising from artificial intelligence services are handled between the user and the corresponding service provider under the applicable terms and law.

Providing an artificial intelligence connection framework does not mean that users can use any third-party artificial intelligence service free of charge, without limits or indefinitely.

## Article 18. Third-party accounts, service authorization and related costs

Some features of ZeroTermux let users use third-party accounts, API keys, access tokens, service addresses and other authorization information that they have obtained themselves.

The software provides the technical means to connect. This does not mean that the project can grant account permissions, service quotas or other entitlements on behalf of third-party service providers.

Users should make sure that their accounts, authorization information and use of services comply with applicable law and the corresponding terms of service.

Third-party service providers may independently impose account restrictions, identity verification, interface changes, service suspensions, billing changes or other measures.

ZeroTermux cannot lift account restrictions, restore service eligibility, process refunds or guarantee continued availability on behalf of third-party service providers.

Downloading runtime environments, system images, packages and plugins, and using data sync, remote connections, artificial intelligence connections and other network features, may use network traffic, storage and other resources.

Some third-party services may involve paid subscriptions, API call fees, server costs or other service fees.

Automated tasks, third-party API requests and other network operations started through the software may also incur costs.

Features that the software provides free of charge do not mean that the third-party services, network resources or infrastructure they rely on are free.

Users should pay attention to the billing, usage quotas and resource limits of the services concerned.

Disputes arising from third-party services themselves are handled, and the responsible party determined, according to the actual service relationship, the relevant terms of service and applicable law.

# Chapter 6. Data management and privacy

## Article 19. Backup, restore and data migration

ZeroTermux may provide export, backup, restore, import and cross-version migration of runtime environments.

Because software versions, runtime mechanisms, system architectures, file permissions, third-party components and backup formats may differ, data cannot always be migrated completely between every device, version or runtime environment.

Backups and system packages produced by older versions of ZeroTermux, by Termux or by other software may need format conversion, configuration changes or other compatibility work.

The project does not guarantee that every backup can be restored, or that a restored environment is identical to the original.

Backups may contain user files, account information, credentials, private keys, application settings and other sensitive data.

Users should manage backups properly and avoid uploading backups that have not been suitably handled to untrusted services or giving them to unauthorized third parties.

Users are advised to back up important files, runtime environments, settings and credentials independently and regularly.

Before migrating environments, upgrading the software, restoring or deleting, users are advised to keep the original backup and to deal with the old data only after confirming that the new environment works.

## Article 20. Data sync and external storage services

ZeroTermux may connect to external services through WebDAV, Cloudflare Workers, SFTP and other means to sync settings, credentials or other data.

In these features ZeroTermux provides the sync client, protocol support, configuration interfaces and help with deployment.

Unless the project states otherwise, ZeroTermux does not provide or operate the cloud storage servers, WebDAV services, SFTP servers, Cloudflare Workers services or other external sync infrastructure that users use.

Users can choose third-party services or deploy such services themselves according to their needs.

The operation, maintenance, access control, data storage and security policies of external services are the responsibility of the corresponding service provider or the person who deployed and manages them.

The software providing deployment templates, automated deployment or other help does not mean that the external service is operated, hosted or maintained by ZeroTermux.

Users should confirm for themselves how far the services they use can be trusted, their terms of service, privacy policies and settings, and should keep service addresses, credentials, encryption keys and other necessary information safe.

Network faults, service problems, configuration mistakes, sync conflicts, device problems and other factors may cause sync to fail or be delayed, or data to be overwritten, lost or inconsistent.

Sync cannot fully replace independent backups.

Users are advised to use suitable encryption and backups for important data and credentials.

For sync services that users deploy themselves, resource usage, renewal, access control, security updates, data retention and running costs are the responsibility of the person who deployed or manages the service, or of the service provider, according to the actual circumstances.

## Article 21. Data processing and privacy protection

ZeroTermux is designed mainly around local operation, environment management and connections that the user configures.

In providing its features, the software may save settings locally, record running state, access files, communicate over the network and use external services the user has configured.

When users configure or use third-party services through the software, those services may process user data according to their own implementation, terms of service and privacy policies.

Users should learn how third-party services process data before using them.

Third-party plugins and programs installed in runtime environments may also process data on their own. Their behavior is not in itself the data processing of the ZeroTermux application.

The project bears responsibility according to law for the data processing it carries out itself.

# Chapter 7. Release, maintenance and limits of use

## Article 22. Test versions and experimental features

Test, development and preview versions of ZeroTermux, and features marked as experimental, may not have been fully verified.

Such versions and features may:

* not be fully implemented;
* fall short of release versions in performance or compatibility;
* cause problems in the application, runtime environments or the system;
* change configuration formats, data structures or the way they are used;
* be unable to work directly with current data in later versions;
* be changed, replaced or withdrawn;
* contain undiscovered security problems or other defects.

A feature being marked as experimental, or passing tests on some devices, does not mean that it is stable on every device, system version and use case.

Users are advised to use such versions and features only when they have the necessary backups and means of recovery.

Test versions and experimental features are not suitable as the only tool for running and managing critical business, production systems or important data.

## Article 23. Software updates and maintenance

ZeroTermux is an evolving open-source project. Its features, interface, runtime mechanisms, third-party dependencies and the ways it connects to services may change as the project develops.

The project may change, replace, stop maintaining or remove features in view of technical developments, security requirements, upstream changes, available maintenance effort and user needs.

The project does not promise that any particular feature, runtime method, software version or third-party service will be provided permanently.

Software updates may affect existing settings, plugin compatibility, runtime environments and the way the software is used.

Before an important upgrade, users are advised to read the release notes and back up important data.

Issue reports, technical discussions and community support offered by the project do not form a technical support agreement with fixed response times, deadlines for fixes or a guarantee of continued service.

## Article 24. Official versions and modified third-party versions

The source code of ZeroTermux can be used, modified and redistributed under the applicable open-source licenses.

Third parties may make modified versions, derivative projects or other independent distributions based on this project.

Versions not published or maintained by the ZeroTermux project may differ from the official versions in features, security, data processing, update mechanisms and related services.

The project gives no guarantee for modifications and distribution carried out independently by third parties, or for their effects.

A modified third-party version that uses the same or a similar project name, interface or logo is not thereby published, maintained or approved by the ZeroTermux project.

Users are advised to obtain the software through trusted channels and to tell official releases apart from modified third-party versions.

Where the project provides package signatures, signing certificate fingerprints, checksums or other information for verifying the source, users are advised to verify the source and integrity of the software as the official instructions describe.

This article does not limit the rights to use, modify and redistribute that users have under the open-source licenses.

The official release channels and instructions for verifying the software are given in Chapter 9 of this statement.

## Article 25. Technical documentation, examples and community content

The ZeroTermux project may provide technical documentation, configuration examples, guides, example scripts and other reference material.

Such material may be written for particular software versions, device conditions, runtime methods or use cases.

Because of software updates, changes in third-party components and other factors, such material may be out of date, incomplete or unsuitable for the current environment.

Users should judge whether such material applies to their own device, software version and environment, and verify it before acting on it.

Articles, comments, technical advice, scripts, settings and other content published independently by community members do not in themselves represent the position or commitments of the ZeroTermux project.

## Article 26. Critical business and high-risk uses

ZeroTermux is a general-purpose Linux environment and session manager. It is not designed for life safety, medical control, public safety, control of critical infrastructure or other uses that require special safety certification.

For production systems, critical business, high-value data and other higher-risk uses, users should set up independent security management, access control, backups, monitoring and recovery according to their needs.

Users should not rely only on this software and its runtime environments to keep important business running or to protect the integrity of critical data.

For uses subject to special industry standards, compliance requirements or safety certification, users should assess separately whether the software meets those requirements.

This article describes the suitability and risks of the software. It does not impose any additional restriction on the lawful rights of use that users have under the open-source licenses.

# Chapter 8. Legal notices

## Article 27. No warranty

To the maximum extent permitted by applicable law and the relevant open-source licenses, ZeroTermux and its related software, components, features and materials are provided "AS IS" and "AS AVAILABLE".

Unless the law provides otherwise or the rights holders have expressly promised otherwise in writing, the software comes without any express or implied warranty, including but not limited to:

* merchantability;
* fitness for a particular purpose;
* completeness of features;
* accuracy and reliability;
* security and stability;
* non-infringement of third-party rights;
* continued availability and compatibility.

The project does not guarantee that the software will run continuously, without interruption or without errors, or that every known or unknown problem will be fixed.

Users should assess whether the software is suitable for their particular purpose in light of how they will use it.

Project documentation, feature descriptions, performance tests, development plans, community discussions and other introductory material do not constitute separate guarantees of software quality, performance or service, unless they constitute a promise by law or have been expressly agreed otherwise.

## Article 28. Limitation of liability and protection of user rights

To the maximum extent permitted by applicable law and the relevant open-source licenses, the ZeroTermux project, developers, maintainers, contributors and related rights holders are not liable for damages that can lawfully be excluded or limited arising from the use of, inability to use, or reliance on the software and related third-party components.

Such losses include but are not limited to:

* loss, corruption, overwriting or disclosure of data;
* problems with devices, operating systems or runtime environments;
* damage to local or remote systems;
* loss of accounts, credentials or other resources;
* interruption of network connections and third-party services;
* incompatibility of software, plugins or runtime environments;
* business interruption, loss of income and loss of expected profit;
* additional costs for recovery, repair, network use and services;
* other direct, indirect, incidental, special or consequential losses.

The liability of each party is determined according to what it actually did, the features or services it provided, applicable law and the relevant agreements.

This statement does not exclude or limit any liability that cannot lawfully be excluded or limited, including intentional misconduct, gross negligence, personal injury and other cases for which applicable law does not allow exemption.

Nor does this statement require users to give up statutory rights, to bear the full responsibility of other parties, or to accept additional restrictions incompatible with the open-source licenses.

Reading, being aware of or confirming this statement shall not be taken as giving up rights and remedies that cannot lawfully be excluded or limited.

## Article 29. Open-source licenses and intellectual property

ZeroTermux and its related components are licensed and distributed under their respective applicable open-source licenses.

This statement does not replace the project's open-source licenses, does not change the scope of what those licenses grant, and does not add restrictions incompatible with them to the rights users have already obtained under them.

This statement does not restrict commercial use, research, modification, redistribution or other activities that users are already authorized to carry out under the applicable open-source licenses.

Names, trademarks, logos and other intellectual property of third-party projects referred to in the software belong to their respective rights holders.

The rights to use, modify and redistribute software granted by open-source licenses do not in themselves include permission to use the related trademarks, brand logos or other separate rights.

Matters of open-source licensing are governed by the corresponding open-source licenses.

The project license and the notices for third-party components are available here:

* Project license: GNU General Public License version 3, https://github.com/hanxinhao000/ZeroTermux-Next/blob/main/LICENSE;
* Third-party open-source components and their license notices: https://github.com/hanxinhao000/ZeroTermux-Next/blob/main/THIRD_PARTY_NOTICES.md.

## Article 30. Governing law and severability

This statement explains the nature of ZeroTermux, the risks of using it and the related responsibilities. It does not replace applicable law or the relevant open-source licenses.

This statement shall be interpreted and enforced to the extent permitted by applicable law.

Where this statement conflicts with mandatory provisions of applicable law, the mandatory provisions prevail.

If any part of this statement is held invalid, unenforceable or in conflict with applicable law, the remaining parts continue to apply to the extent permitted by law.

On matters of open-source licensing, this statement shall not be used to reduce or restrict the rights that the relevant open-source licenses have already granted to users.

# Chapter 9. Management of this statement and contact channels

## Article 31. Languages and the reference version

ZeroTermux may provide its interface, documentation, risk notices and translations of this statement in several languages.

The Simplified Chinese version of this statement is the maintained base text and the reference for translations.

Because of differences in wording, terminology, translation progress and region, versions in different languages may differ slightly.

Where versions of this statement in different languages are ambiguous, inconsistent or in conflict, the Simplified Chinese version prevails to the extent permitted by applicable law.

Where applicable law requires a version in the local language to prevail, or has other mandatory provisions on the language or interpretation of this statement, those provisions apply.

The project will keep the language versions consistent in a reasonable way and correct translation errors or ambiguous wording as needed.

No language version shall be interpreted as excluding the rights users have under applicable law and the open-source licenses.

## Article 32. Updates and effect of this statement

The project may update this statement in view of changes in the software's features, technical developments, maintenance needs and the requirements of applicable law.

Updated statements will be published in the application, in the project's official repository or through other official channels, with the corresponding version and effective date.

For substantive changes concerning significant usage risks, the limits of responsibility or user rights, the project will explain or point them out in an appropriate way.

Updates to this statement do not retroactively restrict rights that users have already obtained under the applicable open-source licenses or the law.

Users can read the version currently in effect through the related entry in the application and through the project's official channels.

## Article 33. Official channels and verifying the source of the software

Project materials, official versions, release notes, open-source licenses and other related information are those published by the project through official channels.

The official channels are:

* Project website: https://zerotermux.dev;
* Official source repository: https://github.com/hanxinhao000/ZeroTermux-Next;
* Official release downloads: https://get.zerotermux.dev;
* Official documentation: https://wiki.zerotermux.dev;
* Official community and contact channels: as announced through the official public channels;

Users are advised to verify information about the project, the source of the software and update contents through the channels above.

Information published on third-party websites, communities, mirror sites or other channels does not in itself represent an official statement of the ZeroTermux project.

## Article 34. Issue reports and security reports

If you find software defects, compatibility problems, security vulnerabilities or other problems while using ZeroTermux, you are welcome to report them through the project's official repository and community channels.

For security vulnerabilities, disclosed credentials or other sensitive security problems, please use the security reporting channel published by the project first, and avoid making public any sensitive information that could cause further harm.

Before submitting issue reports, logs, screenshots or other debugging material, please check whether they contain passwords, private keys, access tokens, personal information or other sensitive content, and remove it where necessary.

The contact channels are:

* The project repository and the official community and contact channels

ZeroTermux welcomes users and community contributors to take part in building the project and in continually improving its security, stability and experience.

---

Thank you for your understanding, support and contributions to ZeroTermux.

**The ZeroTermux project**
